//! theseus-tg-userbot — minimal JSON-over-stdout MTProto sidecar for Theseus (ADR 0139).
//!
//! Subcommands (all emit strict JSON on stdout):
//!   whoami
//!   dialogs [limit]
//!   topics <chat> [limit]
//!   history <chat> [limit]
//!   search <chat> <query> [limit]
//!   download <chat> <msg_id> <out_path>
//!   upload <chat> <file_path> [caption]
//!   upload-to-topic <chat> <topic_id> <file_path> [caption]
//!   send <chat> <text>
//!   send-to-topic <chat> <topic_id> <text>
//!   login
//!
//! Options:
//!   --session <path>  (or THESEUS_USERBOT_SESSION, default $HOME/theseus/state/userbot/session.sqlite)
//! Creds:
//!   THESEUS_USERBOT_CONFIG (0600 TOML) -> ~/.opencrabs/keys.toml -> TG_API_ID/TG_API_HASH/TG_PHONE.
//!   Never passed via CLI args; api_hash & 2FA password are never printed.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use grammers_client::media::Attribute;
use grammers_client::message::{InputMessage, Message};
use grammers_client::{tl, Client, SignInError};
use grammers_mtsender::SenderPool;
use grammers_session::storages::SqliteSession;
use grammers_session::types::PeerRef;

struct Creds {
    api_id: i32,
    api_hash: String,
    phone: String,
}

fn jstr(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn jopt(s: Option<&str>) -> String {
    match s {
        Some(v) => jstr(v),
        None => "null".to_owned(),
    }
}

fn home_dir() -> String {
    std::env::var("HOME").unwrap_or_else(|_| ".".to_owned())
}

fn load_creds_from_toml(path: &str) -> Option<Creds> {
    let raw = std::fs::read_to_string(path).ok()?;
    let v: toml::Value = toml::from_str(&raw).ok()?;
    let ub = v
        .get("channels")
        .and_then(|c| c.get("telegram"))
        .and_then(|t| t.get("userbot"))
        .unwrap_or(&v);
    let api_id: i32 = ub
        .get("api_id")
        .and_then(|x| x.as_integer().or_else(|| x.as_str().and_then(|s| s.parse().ok())))?
        .try_into()
        .ok()?;
    let api_hash = ub.get("api_hash")?.as_str()?.to_owned();
    let phone = ub
        .get("phone")
        .and_then(|x| x.as_str())
        .unwrap_or_default()
        .to_owned();
    Some(Creds { api_id, api_hash, phone })
}

fn load_creds() -> anyhow::Result<Creds> {
    let mut candidates = Vec::new();
    if let Ok(p) = std::env::var("THESEUS_USERBOT_CONFIG") {
        if !p.is_empty() {
            candidates.push(p);
        }
    }
    let home = home_dir();
    candidates.push(format!("{home}/theseus/state/userbot/creds.toml"));
    candidates.push(format!("{home}/.opencrabs/keys.toml"));

    for p in &candidates {
        if let Some(c) = load_creds_from_toml(p) {
            return Ok(c);
        }
    }
    let api_id: i32 = std::env::var("TG_API_ID")
        .map_err(|_| anyhow::anyhow!("missing userbot credentials (THESEUS_USERBOT_CONFIG or TG_API_ID)"))?
        .parse()?;
    let api_hash = std::env::var("TG_API_HASH")
        .map_err(|_| anyhow::anyhow!("missing TG_API_HASH"))?;
    let phone = std::env::var("TG_PHONE").unwrap_or_default();
    Ok(Creds { api_id, api_hash, phone })
}

async fn resolve_peer(client: &Client, who: &str) -> anyhow::Result<PeerRef> {
    if let Ok(id) = who.parse::<i64>() {
        let mut dialogs = client.iter_dialogs();
        while let Some(d) = dialogs.next().await? {
            if d.peer().id().bot_api_dialog_id() == Some(id) || d.peer().id().bare_id() == Some(id) {
                return Ok(d.peer_ref());
            }
        }
        anyhow::bail!("peer {id} not found in dialogs");
    }
    let uname = who.strip_prefix('@').unwrap_or(who);
    let peer = client
        .resolve_username(uname)
        .await?
        .ok_or_else(|| anyhow::anyhow!("cannot resolve peer: {who}"))?;
    peer.to_ref()
        .await
        .map_err(|e| anyhow::anyhow!("to_ref failed: {e}"))?
        .ok_or_else(|| anyhow::anyhow!("peer {who} has no access hash"))
}

async fn require_open_topic(client: &Client, peer: PeerRef, topic_id: i32) -> anyhow::Result<()> {
    let res = client
        .invoke(&tl::functions::messages::GetForumTopicsById {
            peer: peer.into(),
            topics: vec![topic_id],
        })
        .await?;
    let tl::enums::messages::ForumTopics::Topics(topics) = res;
    for topic in topics.topics {
        if let tl::enums::ForumTopic::Topic(topic) = topic
            && topic.id == topic_id
        {
            anyhow::ensure!(!topic.closed, "forum topic {topic_id} is closed");
            return Ok(());
        }
    }
    anyhow::bail!("forum topic {topic_id} not found in destination chat");
}

fn message_topic(message: &Message) -> Option<i32> {
    match message.reply_header()? {
        tl::enums::MessageReplyHeader::Header(header) if header.forum_topic => {
            header.reply_to_top_id.or(header.reply_to_msg_id)
        }
        _ => None,
    }
}

async fn send_write(
    client: &Client,
    peer: PeerRef,
    message: InputMessage,
    topic_id: Option<i32>,
) -> anyhow::Result<String> {
    // Telegram routes a new forum message by the topic's root message ID.
    // top_msg_id is only needed when replying to a *different* message in that topic.
    let sent = client.send_message(peer, message.reply_to(topic_id)).await?;
    let id = sent.id();
    let Some(expected) = topic_id else {
        return Ok(format!("{{\"ok\":true,\"message_id\":{id}}}"));
    };
    // A short send response can omit the reply header. Keep the message ID
    // even if the read-back fails, so a failed verification isn't a retry signal.
    let actual = match message_topic(&sent) {
        Some(actual) => Some(actual),
        None => client
            .get_messages_by_id(peer, &[id])
            .await
            .ok()
            .and_then(|msgs| msgs.into_iter().flatten().next())
            .and_then(|m| message_topic(&m)),
    };
    let verified = actual == Some(expected);
    let actual = actual.map_or_else(|| "null".into(), |id| id.to_string());
    Ok(format!(
        "{{\"ok\":true,\"message_id\":{id},\"topic_id\":{actual},\"topic_verified\":{verified}}}"
    ))
}

async fn await_file(path: &Path, mins: u64) -> anyhow::Result<String> {
    let _ = tokio::fs::remove_file(path).await;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(60 * mins);
    loop {
        if let Ok(s) = tokio::fs::read_to_string(path).await {
            let trimmed = s.trim().to_owned();
            if !trimmed.is_empty() {
                let _ = tokio::fs::remove_file(path).await;
                return Ok(trimmed);
            }
        }
        anyhow::ensure!(
            tokio::time::Instant::now() < deadline,
            "timed out waiting for {}",
            path.display()
        );
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
}

async fn run_cmd(client: &Client, creds: &Creds, session_path: &Path, args: &[String]) -> anyhow::Result<String> {
    let cmd = args.first().map(|s| s.as_str()).unwrap_or("whoami");
    match cmd {
        "whoami" => {
            if !client.is_authorized().await? {
                anyhow::bail!("not authorized — import session or run login");
            }
            let me = client.get_me().await?;
            Ok(format!(
                "{{\"ok\":true,\"id\":{},\"first_name\":{},\"username\":{}}}",
                me.raw.id(),
                jopt(me.first_name()),
                jopt(me.username()),
            ))
        }
        "dialogs" => {
            let limit: usize = args.get(1).and_then(|s| s.parse().ok()).unwrap_or(50).min(200);
            let mut dialogs = client.iter_dialogs();
            let mut rows = Vec::new();
            while let Some(d) = dialogs.next().await? {
                let peer = d.peer();
                let id = peer.id().bot_api_dialog_id().unwrap_or_else(|| peer.id().bare_id().unwrap_or(0));
                rows.push(format!(
                    "{{\"id\":{},\"name\":{},\"username\":{}}}",
                    id,
                    jstr(peer.name().unwrap_or("")),
                    jopt(peer.username()),
                ));
                if rows.len() >= limit {
                    break;
                }
            }
            Ok(format!("{{\"ok\":true,\"count\":{},\"dialogs\":[{}]}}", rows.len(), rows.join(",")))
        }
        "topics" => {
            let who = args.get(1).ok_or_else(|| anyhow::anyhow!("usage: topics <chat> [limit]"))?;
            let limit: i32 = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(100).min(100);
            let peer_ref = resolve_peer(client, who).await?;
            let input_peer: tl::enums::InputPeer = peer_ref.into();
            let res = client
                .invoke(&tl::functions::messages::GetForumTopics {
                    peer: input_peer,
                    q: None,
                    offset_date: 0,
                    offset_id: 0,
                    offset_topic: 0,
                    limit,
                })
                .await?;
            let tl::enums::messages::ForumTopics::Topics(ft) = res else {
                anyhow::bail!("unexpected forum topics response");
            };
            let mut rows = Vec::new();
            for t in ft.topics {
                if let tl::enums::ForumTopic::Topic(topic) = t {
                    rows.push(format!(
                        "{{\"id\":{},\"title\":{},\"top_message\":{},\"closed\":{},\"pinned\":{}}}",
                        topic.id,
                        jstr(&topic.title),
                        topic.top_message,
                        topic.closed,
                        topic.pinned,
                    ));
                }
            }
            Ok(format!("{{\"ok\":true,\"count\":{},\"topics\":[{}]}}", rows.len(), rows.join(",")))
        }
        "history" => {
            let who = args.get(1).ok_or_else(|| anyhow::anyhow!("usage: history <chat> [limit]"))?;
            let limit: usize = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(30).min(200);
            let peer = resolve_peer(client, who).await?;
            let mut iter = client.iter_messages(peer).limit(limit);
            let mut rows = Vec::new();
            while let Some(m) = iter.next().await? {
                rows.push(format!(
                    "{{\"id\":{},\"date\":{},\"text\":{},\"has_media\":{}}}",
                    m.id(),
                    m.date().timestamp(),
                    jstr(m.text()),
                    m.media().is_some(),
                ));
            }
            Ok(format!("{{\"ok\":true,\"count\":{},\"messages\":[{}]}}", rows.len(), rows.join(",")))
        }
        "search" => {
            let who = args.get(1).ok_or_else(|| anyhow::anyhow!("usage: search <chat> <query> [limit]"))?;
            let q = args.get(2).ok_or_else(|| anyhow::anyhow!("usage: search <chat> <query> [limit]"))?;
            let limit: usize = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(30).min(200);
            let peer = resolve_peer(client, who).await?;
            let mut iter = client.search_messages(peer).query(q).limit(limit);
            let mut rows = Vec::new();
            while let Some(m) = iter.next().await? {
                rows.push(format!(
                    "{{\"id\":{},\"date\":{},\"text\":{},\"has_media\":{}}}",
                    m.id(),
                    m.date().timestamp(),
                    jstr(m.text()),
                    m.media().is_some(),
                ));
            }
            Ok(format!("{{\"ok\":true,\"count\":{},\"messages\":[{}]}}", rows.len(), rows.join(",")))
        }
        "download" => {
            let who = args.get(1).ok_or_else(|| anyhow::anyhow!("usage: download <chat> <msg_id> <out_path>"))?;
            let msg_id: i32 = args
                .get(2)
                .ok_or_else(|| anyhow::anyhow!("msg_id required"))?
                .parse()?;
            let out_path = args.get(3).ok_or_else(|| anyhow::anyhow!("out_path required"))?;
            let peer = resolve_peer(client, who).await?;
            let msgs = client.get_messages_by_id(peer, &[msg_id]).await?;
            let msg = msgs
                .into_iter()
                .flatten()
                .next()
                .ok_or_else(|| anyhow::anyhow!("message {msg_id} not found"))?;
            let media = msg.media().ok_or_else(|| anyhow::anyhow!("message {msg_id} has no media"))?;
            client.download_media(&media, out_path).await?;
            let size = std::fs::metadata(out_path).map(|m| m.len()).unwrap_or(0);
            Ok(format!("{{\"ok\":true,\"path\":{},\"bytes\":{}}}", jstr(out_path), size))
        }
        "upload" | "upload-to-topic" | "send" | "send-to-topic" | "upload-video-to-topic" => {
            let who = args.get(1).ok_or_else(|| anyhow::anyhow!("chat required"))?;
            let (topic_id, payload_index) = if cmd.ends_with("-to-topic") {
                let topic_id: i32 = args
                    .get(2)
                    .ok_or_else(|| anyhow::anyhow!("topic_id required"))?
                    .parse()?;
                anyhow::ensure!(
                    topic_id > 1,
                    "topic_id must identify a non-General forum topic"
                );
                (Some(topic_id), 3)
            } else {
                (None, 2)
            };
            let uploading = cmd.starts_with("upload");
            let payload = args.get(payload_index).ok_or_else(|| {
                anyhow::anyhow!(if uploading { "file_path required" } else { "text required" })
            })?;
            let video = if cmd == "upload-video-to-topic" {
                let field = |i: usize| args.get(payload_index + i)
                    .ok_or_else(|| anyhow::anyhow!("video width, height and duration required"));
                let w: i32 = field(1)?.parse()?;
                let h: i32 = field(2)?.parse()?;
                let seconds: f64 = field(3)?.parse()?;
                anyhow::ensure!((1..=4096).contains(&w) && (1..=4096).contains(&h), "invalid video dimensions");
                anyhow::ensure!(seconds > 0.0 && seconds < 86400.0, "invalid video duration");
                anyhow::ensure!(payload.ends_with(".mp4"), "streaming upload requires an MP4");
                Some(Attribute::Video { round_message: false, supports_streaming: true,
                    duration: Duration::from_secs_f64(seconds), w, h })
            } else {
                None
            };
            let peer = resolve_peer(client, who).await?;
            if let Some(id) = topic_id {
                require_open_topic(client, peer, id).await?;
            }
            let message = if uploading {
                let caption_offset = if video.is_some() { 4 } else { 1 };
                let caption = args.get(payload_index + caption_offset).map(String::as_str).unwrap_or("");
                let uploaded = client.upload_file(payload).await?;
                let captioned = InputMessage::new().text(caption);
                if let Some(attribute) = video {
                    captioned.mime_type("video/mp4").document(uploaded).attribute(attribute)
                } else {
                    captioned.document(uploaded)
                }
            } else {
                InputMessage::from(payload.as_str())
            };
            send_write(client, peer, message, topic_id).await
        }
        "login" => {
            if client.is_authorized().await? {
                let me = client.get_me().await?;
                return Ok(format!(
                    "{{\"ok\":true,\"already_authorized\":true,\"id\":{},\"first_name\":{}}}",
                    me.raw.id(),
                    jopt(me.first_name()),
                ));
            }
            let base = session_path.parent().unwrap_or_else(|| Path::new("."));
            let token = client.request_login_code(&creds.phone, &creds.api_hash).await?;
            eprintln!("CODE_SENT");
            let code = await_file(&base.join("code.txt"), 10).await?;
            let user = match client.sign_in(&token, &code).await {
                Ok(u) => u,
                Err(SignInError::PasswordRequired(pw)) => {
                    eprintln!("PASSWORD_REQUIRED");
                    let pass = match std::env::var("TG_2FA_PASSWORD") {
                        Ok(p) if !p.is_empty() => p,
                        _ => await_file(&base.join("password.txt"), 10).await?,
                    };
                    client.check_password(pw, pass).await?
                }
                Err(e) => return Err(e.into()),
            };
            Ok(format!(
                "{{\"ok\":true,\"authorized\":true,\"id\":{},\"first_name\":{}}}",
                user.raw.id(),
                jopt(user.first_name()),
            ))
        }
        other => anyhow::bail!("unknown subcommand: {other}"),
    }
}

#[tokio::main]
async fn main() {
    let raw_args: Vec<String> = std::env::args().skip(1).collect();
    let mut session_path = std::env::var("THESEUS_USERBOT_SESSION")
        .unwrap_or_else(|_| format!("{}/theseus/state/userbot/session.sqlite", home_dir()));
    let mut pos = Vec::new();
    let mut i = 0;
    while i < raw_args.len() {
        if raw_args[i] == "--session" && i + 1 < raw_args.len() {
            session_path = raw_args[i + 1].clone();
            i += 2;
        } else {
            pos.push(raw_args[i].clone());
            i += 1;
        }
    }

    let result: anyhow::Result<String> = async {
        let creds = load_creds()?;
        let sp = PathBuf::from(&session_path);
        if let Some(parent) = sp.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let session = Arc::new(SqliteSession::open(&sp).await?);
        let pool = SenderPool::new(Arc::clone(&session), creds.api_id);
        let client = Client::new(pool.handle);
        let runner = tokio::spawn(pool.runner.run());
        let out = run_cmd(&client, &creds, &sp, &pos).await;
        runner.abort();
        out
    }
    .await;

    match result {
        Ok(json) => println!("{json}"),
        Err(e) => {
            println!("{{\"ok\":false,\"error\":{}}}", jstr(&e.to_string()));
            std::process::exit(1);
        }
    }
}
