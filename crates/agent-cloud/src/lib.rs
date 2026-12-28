//! The assistant's cloud model with the user's own key: Claude through Anthropic's
//! Messages API, or any chat completions service such as OpenAI's.
//!
//! The key is not a setting. Settings are shown to the assistant and copied
//! between machines; the key stays in its own file in the Cutlass folder,
//! readable by this user only, and is sent only to the service it is for.
//! Credits for a Cutlass-run service will come with accounts.

#![forbid(unsafe_code)]

use std::path::Path;
use std::time::Duration;

use cutlass_agent::{
    ChatModel, ChatTransport, ClaudeModel, Completion, CompletionRequest, Model, ModelError,
};
use cutlass_settings::{ModelChoice, Settings};

/// How long one answer may take.
const ANSWER_WITHIN: Duration = Duration::from_secs(600);

/// The key kept for `provider` in `file`; empty when there is none.
#[must_use]
pub fn key(file: &Path, provider: &str) -> String {
    std::fs::read_to_string(file)
        .ok()
        .and_then(|text| serde_json::from_str::<serde_json::Value>(&text).ok())
        .and_then(|keys| {
            keys.get(provider)
                .and_then(|key| key.as_str())
                .map(str::to_owned)
        })
        .unwrap_or_default()
}

/// Rejects API keys containing control characters or internal whitespace
/// (prevents HTTP header injection and malformed Bearer values).
fn validate_key(raw: &str) -> Result<&str, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(
            "The cloud model has no key yet. Paste yours in Settings › Assistant.".to_owned(),
        );
    }
    if trimmed
        .chars()
        .any(|c| c.is_control() || c.is_ascii_whitespace())
    {
        return Err(
            "The API key contains invalid whitespace or control characters. Copy just the key token."
                .to_owned(),
        );
    }
    Ok(trimmed)
}

/// Scrubs `active_key` and common credential prefixes from upstream error
/// text so provider errors cannot echo secrets into logs or UI messages.
fn redact_secrets(text: &str, active_key: &str) -> String {
    let mut cleaned = if !active_key.is_empty() {
        text.replace(active_key, "[REDACTED]")
    } else {
        text.to_owned()
    };
    for prefix in ["fai_", "sk-", "gsk_", "AIza", "Bearer "] {
        let mut out = String::with_capacity(cleaned.len());
        let mut rest = cleaned.as_str();
        while let Some(idx) = rest.find(prefix) {
            out.push_str(&rest[..idx]);
            out.push_str(prefix);
            out.push_str("[REDACTED]");
            let after = &rest[idx + prefix.len()..];
            let end = after
                .find(|c: char| c.is_whitespace() || is_secret_delim(c))
                .unwrap_or(after.len());
            rest = &after[end..];
        }
        out.push_str(rest);
        cleaned = out;
    }
    cleaned
}

fn is_secret_delim(c: char) -> bool {
    matches!(c, '"' | '\'' | ',' | ';' | ')' | '}' | ']' | ':')
}

/// Keep `key` for `provider` in `file`, or forget it when it is empty. The
/// file is readable by this user only.
pub fn set_key(file: &Path, provider: &str, key: &str) -> Result<(), String> {
    let mut keys = std::fs::read_to_string(file)
        .ok()
        .and_then(|text| {
            serde_json::from_str::<serde_json::Map<String, serde_json::Value>>(&text).ok()
        })
        .unwrap_or_default();
    if key.trim().is_empty() {
        keys.remove(provider);
    } else {
        let valid = validate_key(key)?;
        keys.insert(provider.to_owned(), valid.into());
    }
    let failed = |error: std::io::Error| format!("the key was not saved: {error}");
    if let Some(parent) = file.parent() {
        std::fs::create_dir_all(parent).map_err(failed)?;
    }
    let text = serde_json::Value::Object(keys).to_string();
    #[cfg(unix)]
    {
        use std::io::Write;
        use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
        let mut out = std::fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .open(file)
            .map_err(failed)?;
        // A file made before keeps its mode; narrow it too.
        out.set_permissions(std::fs::Permissions::from_mode(0o600))
            .map_err(failed)?;
        out.write_all(text.as_bytes()).map_err(failed)
    }
    #[cfg(not(unix))]
    {
        std::fs::write(file, text).map_err(failed)
    }
}

/// HTTPS posts to one service with its headers, the key among them.
pub struct CloudHttp {
    pub(crate) http: cutlass_download::Http,
    url: String,
    headers: Vec<(String, String)>,
    secret: String,
}

impl ChatTransport for CloudHttp {
    fn post(&mut self, body: &str) -> Result<String, ModelError> {
        let headers: Vec<(&str, &str)> = self
            .headers
            .iter()
            .map(|(name, value)| (name.as_str(), value.as_str()))
            .collect();
        let posted = self.http.post(&self.url, &headers, body).map_err(|error| {
            ModelError::Inner(format!(
                "the cloud model did not answer: {}",
                redact_secrets(&error.to_string(), &self.secret)
            ))
        })?;
        if (200..300).contains(&posted.status) {
            return Ok(posted.body);
        }
        // An error body in JSON is the service's own explanation.
        if serde_json::from_str::<serde_json::Value>(&posted.body)
            .is_ok_and(|value| value.get("error").is_some())
        {
            return Ok(redact_secrets(&posted.body, &self.secret));
        }
        let snippet: String = posted.body.chars().take(300).collect();
        Err(ModelError::Inner(format!(
            "the cloud model answered {}: {}",
            posted.status,
            redact_secrets(&snippet, &self.secret)
        )))
    }
}

/// The cloud model, by whose API it speaks.
pub enum Cloud {
    /// Anthropic's Messages API.
    Claude(ClaudeModel<CloudHttp>),
    /// A chat completions service.
    Chat(ChatModel<CloudHttp>),
}

impl Cloud {
    /// Puts `prompt` in place of the editing prompt, for one job without
    /// tools, such as translating captions.
    #[must_use]
    pub fn with_system(self, prompt: &str) -> Self {
        match self {
            Self::Claude(model) => Self::Claude(model.with_system(prompt)),
            Self::Chat(model) => Self::Chat(model.with_system(prompt)),
        }
    }
}

impl Model for Cloud {
    fn complete(&mut self, request: &CompletionRequest) -> Result<Completion, ModelError> {
        match self {
            Self::Claude(model) => model.complete(request),
            Self::Chat(model) => model.complete(request),
        }
    }
}

/// The cloud model `settings` choose, with `key`, told `context` after the
/// system prompt.
pub fn model(settings: &Settings, key: &str, context: &str) -> Result<Cloud, String> {
    let choice = &settings.model;
    let clean_key = validate_key(key)?;
    let name = choice.cloud_name.trim();
    if name.is_empty() {
        return Err("Name the cloud model in Settings › Assistant.".to_owned());
    }
    let http = cutlass_download::Http::patient(ANSWER_WITHIN);
    let json = ("Content-Type".to_owned(), "application/json".to_owned());
    if choice.cloud_provider == ModelChoice::OPENAI {
        let mut url = if choice.cloud_url.trim().is_empty() {
            cutlass_settings::OPENAI_CHAT_URL.to_owned()
        } else {
            choice.cloud_url.trim().to_owned()
        };
        if url.ends_with("/v1") || url.ends_with("/v1/") {
            url = format!("{}/chat/completions", url.trim_end_matches('/'));
        }
        if !url.starts_with("https://")
            || url.contains('@')
            || url
                .chars()
                .any(|c| c.is_control() || c.is_ascii_whitespace())
        {
            return Err(format!(
                "The cloud address must be a clean https:// URL without embedded credentials, not {url}"
            ));
        }
        let transport = CloudHttp {
            http,
            url,
            headers: vec![
                json,
                ("Authorization".to_owned(), format!("Bearer {clean_key}")),
            ],
            secret: clean_key.to_owned(),
        };
        return Ok(Cloud::Chat(
            ChatModel::new(transport, name).with_context(context),
        ));
    }
    let mut headers = vec![
        json,
        ("x-api-key".to_owned(), clean_key.to_owned()),
        (
            "anthropic-version".to_owned(),
            cutlass_agent::ANTHROPIC_VERSION.to_owned(),
        ),
    ];
    if cutlass_agent::wants_fallback(name) {
        headers.push((
            "anthropic-beta".to_owned(),
            cutlass_agent::FALLBACK_BETA.to_owned(),
        ));
    }
    let transport = CloudHttp {
        http,
        url: cutlass_agent::ANTHROPIC_URL.to_owned(),
        headers,
        secret: clean_key.to_owned(),
    };
    Ok(Cloud::Claude(
        ClaudeModel::new(transport, name).with_context(context),
    ))
}

#[cfg(test)]
mod tests {
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;

    use cutlass_agent::{ChatTransport, CompletionRequest, Message, Model};

    use super::{CloudHttp, key, set_key};

    #[test]
    fn a_key_is_kept_apart_readable_by_this_user_only_and_forgotten() {
        let dir = std::env::temp_dir().join(format!("cutlass-keys-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let file = dir.join("Assistant").join("keys.json");
        assert_eq!(key(&file, "claude"), "");
        set_key(&file, "claude", " sk-test ").unwrap();
        set_key(&file, "openai", "sk-other").unwrap();
        assert_eq!(key(&file, "claude"), "sk-test");
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&file).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600);
        }
        set_key(&file, "claude", "").unwrap();
        assert_eq!(key(&file, "claude"), "");
        assert_eq!(key(&file, "openai"), "sk-other");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn no_key_or_no_name_is_said_plainly() {
        let settings = cutlass_settings::Settings::default();
        assert!(
            super::model(&settings, "", "")
                .err()
                .unwrap()
                .contains("no key")
        );
        let mut unnamed = settings.clone();
        unnamed.model.cloud_name.clear();
        assert!(
            super::model(&unnamed, "k", "")
                .err()
                .unwrap()
                .contains("Name")
        );
        let mut plain = settings;
        plain.model.cloud_provider = cutlass_settings::ModelChoice::OPENAI.to_owned();
        plain.model.cloud_url = "http://example.com/v1/chat/completions".to_owned();
        assert!(
            super::model(&plain, "k", "")
                .err()
                .unwrap()
                .contains("https://")
        );
    }

    #[test]
    fn a_job_prompt_takes_the_place_of_the_editing_prompt() {
        let ask = CompletionRequest {
            messages: vec![Message::User {
                text: "hi".to_owned(),
            }],
            tools: Vec::new(),
        };
        let mut settings = cutlass_settings::Settings::default();
        let claude = super::model(&settings, "k", "notes")
            .unwrap()
            .with_system("Translate.");
        let super::Cloud::Claude(claude) = claude else {
            panic!("not Claude");
        };
        assert_eq!(claude.body(&ask)["system"][0]["text"], "Translate.");
        settings.model.cloud_provider = cutlass_settings::ModelChoice::OPENAI.to_owned();
        let chat = super::model(&settings, "k", "notes")
            .unwrap()
            .with_system("Translate.");
        let super::Cloud::Chat(chat) = chat else {
            panic!("not chat completions");
        };
        assert_eq!(chat.body(&ask)["messages"][0]["content"], "Translate.");
    }

    /// A Messages API stand-in on this machine: it checks the key and the
    /// version, then answers.
    #[test]
    fn claude_is_asked_with_the_key_and_its_answer_read() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut head = Vec::new();
            let mut length = 0;
            loop {
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                if line.trim().is_empty() {
                    break;
                }
                if let Some(value) = line.to_ascii_lowercase().strip_prefix("content-length:") {
                    length = value.trim().parse().unwrap();
                }
                head.push(line.trim().to_owned());
            }
            let mut body = vec![0; length];
            reader.read_exact(&mut body).unwrap();
            let answer = r#"{"type":"message","stop_reason":"end_turn","content":[{"type":"text","text":"hi from claude"}]}"#;
            let mut stream = stream;
            write!(
                stream,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{answer}",
                answer.len()
            )
            .unwrap();
            (head, String::from_utf8(body).unwrap())
        });
        let transport = CloudHttp {
            http: cutlass_download::Http::new(),
            url: format!("http://127.0.0.1:{port}/v1/messages"),
            headers: vec![
                ("x-api-key".to_owned(), "sk-test".to_owned()),
                (
                    "anthropic-version".to_owned(),
                    cutlass_agent::ANTHROPIC_VERSION.to_owned(),
                ),
                ("Content-Type".to_owned(), "application/json".to_owned()),
            ],
            secret: "sk-test".to_owned(),
        };
        let mut model = cutlass_agent::ClaudeModel::new(transport, "claude-opus-5-5");
        let completion = model
            .complete(&CompletionRequest {
                messages: vec![Message::User {
                    text: "hello".to_owned(),
                }],
                tools: cutlass_agent::tool_definitions(),
            })
            .unwrap();
        assert_eq!(completion.text, "hi from claude");
        let (head, body) = server.join().unwrap();
        assert!(head[0].starts_with("POST /v1/messages"), "{head:?}");
        let has = |name: &str, value: &str| {
            head.iter().any(|line| {
                line.to_ascii_lowercase()
                    .starts_with(&format!("{name}: {}", value.to_ascii_lowercase()))
            })
        };
        assert!(has("x-api-key", "sk-test"), "{head:?}");
        assert!(
            has("anthropic-version", cutlass_agent::ANTHROPIC_VERSION),
            "{head:?}"
        );
        let sent: serde_json::Value = serde_json::from_str(&body).unwrap();
        assert_eq!(sent["model"], "claude-opus-5-5");
        assert_eq!(sent["messages"][0]["content"], "hello");
        // An error status with the service's JSON reads as its explanation.
        let refused = format!("{}", {
            let mut http = CloudHttp {
                http: cutlass_download::Http::new(),
                url: "http://127.0.0.1:1/v1/messages".to_owned(),
                headers: Vec::new(),
                secret: String::new(),
            };
            http.post("{}").unwrap_err()
        });
        assert!(refused.contains("did not answer"), "{refused}");
    }

    /// The real service, with a key it refuses: the request reaches it over
    /// HTTPS and its refusal reads plainly.
    /// `cargo test -p cutlass-agent-cloud real_service -- --ignored`.
    #[test]
    #[ignore = "reaches api.anthropic.com"]
    fn the_real_service_names_a_wrong_key() {
        let settings = cutlass_settings::Settings::default();
        let mut model = super::model(&settings, "sk-ant-not-a-key", "").unwrap();
        let error = model
            .complete(&CompletionRequest {
                messages: vec![Message::User {
                    text: "hi".to_owned(),
                }],
                tools: cutlass_agent::tool_definitions(),
            })
            .unwrap_err()
            .to_string();
        eprintln!("{error}");
        assert!(error.contains("invalid x-api-key"), "{error}");
    }

    /// A real answer from Claude, with the key in `ANTHROPIC_API_KEY`:
    /// `ANTHROPIC_API_KEY=... cargo test -p cutlass-agent-cloud real_answer -- --ignored`.
    /// The model is asked to read the project, so the answer comes back
    /// as a tool call; this checks the request is accepted end to end.
    #[test]
    #[ignore = "needs ANTHROPIC_API_KEY and spends a little"]
    fn a_real_answer_comes_back_as_a_tool_call() {
        let key = std::env::var("ANTHROPIC_API_KEY").expect("set ANTHROPIC_API_KEY");
        let settings = cutlass_settings::Settings::default();
        let mut model = super::model(&settings, &key, "").unwrap();
        let completion = model
            .complete(&CompletionRequest {
                messages: vec![Message::User {
                    text: "How many clips are in the project? Read it first.".to_owned(),
                }],
                tools: cutlass_agent::tool_definitions(),
            })
            .unwrap();
        eprintln!("{completion:?}");
        assert!(
            completion
                .calls
                .iter()
                .any(|call| call.name == "draft.query"),
            "{completion:?}"
        );
    }

    #[test]
    fn key_validation_blocks_injection_and_whitespace() {
        assert!(super::validate_key("fai_abc123").is_ok());
        assert!(super::validate_key("sk-test\r\nX-Evil: 1").is_err());
        assert!(super::validate_key("sk-with space").is_err());
        assert!(super::validate_key("   ").is_err());
    }

    #[test]
    fn redact_secrets_scrubs_active_key_and_known_prefixes() {
        let out = super::redact_secrets(
            "bad auth Bearer secret_token_99 and fai_abc123 and sk-xyz999",
            "custom_raw_key_77",
        );
        assert!(!out.contains("secret_token_99"), "{out}");
        assert!(!out.contains("fai_abc123"), "{out}");
        assert!(!out.contains("sk-xyz999"), "{out}");
        let raw = super::redact_secrets("echo custom_raw_key_77 failed", "custom_raw_key_77");
        assert!(!raw.contains("custom_raw_key_77"), "{raw}");
        assert!(raw.contains("[REDACTED]"), "{raw}");
    }

    #[test]
    fn cloud_url_rejects_embedded_credentials() {
        let mut settings = cutlass_settings::Settings::default();
        settings.model.cloud = true;
        settings.model.cloud_provider = cutlass_settings::ModelChoice::OPENAI.to_owned();
        settings.model.cloud_name = "auto/coding:free".to_owned();
        settings.model.cloud_url = "https://user:pass@evil.example.com/v1".to_owned();
        assert!(super::model(&settings, "fai_ok123", "").is_err());
    }
}
