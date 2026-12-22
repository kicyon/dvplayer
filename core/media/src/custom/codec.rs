//! 可逆、无歧义的内部 ID 编码。
//!
//! 聚合层用 `<sourceId>:<rawId>` 定位条目，源内部 ID 不依赖标题或播放地址。
//! 这里统一为 `~<tag>.<base64url(JSON 字符串数组)>`：不含冒号，原样保留
//! 来源侧的原始标识（数字也按字符串编码，原值保存在片段里）。

use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use base64::Engine as _;
use serde_json::Value;

use crate::error::{MediaError, Result};

pub fn encode(tag: &str, parts: &[String]) -> String {
    let json = serde_json::to_vec(parts).unwrap_or_else(|_| b"[]".to_vec());
    format!("~{}.{}", tag, URL_SAFE_NO_PAD.encode(json))
}

pub fn decode(raw: &str) -> Result<(String, Vec<String>)> {
    let invalid = || MediaError::Custom {
        code: "NOT_FOUND".into(),
        message: "选集标识无效，请重新打开详情".into(),
        retryable: false,
    };
    let rest = raw.strip_prefix('~').ok_or_else(invalid)?;
    let (tag, body) = rest.split_once('.').ok_or_else(invalid)?;
    if tag.len() != 1 {
        return Err(invalid());
    }
    let bytes = URL_SAFE_NO_PAD.decode(body).map_err(|_| invalid())?;
    if bytes.len() > 8192 {
        return Err(invalid());
    }
    let values: Vec<Value> = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    let mut parts = Vec::with_capacity(values.len());
    for value in values {
        match value {
            Value::String(text) => parts.push(text),
            Value::Number(number) => parts.push(number.to_string()),
            Value::Bool(flag) => parts.push(flag.to_string()),
            _ => return Err(invalid()),
        }
    }
    Ok((tag.to_string(), parts))
}

pub fn scalar_to_string(value: &Value) -> Option<String> {
    match value {
        Value::String(text) => {
            let trimmed = text.trim();
            (!trimmed.is_empty()).then(|| trimmed.to_string())
        }
        Value::Number(number) => Some(number.to_string()),
        Value::Bool(flag) => Some(flag.to_string()),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_rejects_malformed() {
        let id = encode("e", &["内容:1".into(), "2".into(), "3".into()]);
        assert!(!id.contains(':'));
        assert!(id.starts_with("~e."));
        let (tag, parts) = decode(&id).unwrap();
        assert_eq!(tag, "e");
        assert_eq!(parts, vec!["内容:1", "2", "3"]);
        assert!(decode("bad").is_err());
        assert!(decode("~e.").is_err());
        assert!(decode("~ee.abc").is_err());
    }
}
