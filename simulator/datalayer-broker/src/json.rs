//! Minimal, zero-dependency RFC 8259 top-level JSON string field extractor and encoder
//! for `sim-transport/1` frames (`docs/schema/sim-transport.schema.json`).
//!
//! The broker only inspects top-level string fields (`type`, `from`, `to`, `package`,
//! plus `path`/`uri` for verbose logging) and never modifies routed payload bytes.

#[derive(Debug, Default, PartialEq, Eq)]
pub struct FrameMeta {
    pub msg_type: Option<String>,
    pub from: Option<String>,
    pub to: Option<String>,
    pub package: Option<String>,
    pub path: Option<String>,
    pub uri: Option<String>,
}

/// Parses top-level string fields of a JSON object without allocating a full DOM.
/// Returns `None` if `bytes` is not valid UTF-8 or not a JSON object.
pub fn parse_frame_meta(bytes: &[u8]) -> Option<FrameMeta> {
    let s = std::str::from_utf8(bytes).ok()?;
    let mut p = Parser::new(s);
    p.skip_ws();
    if p.peek() != Some(b'{') {
        return None;
    }
    p.pos += 1;
    let mut meta = FrameMeta::default();
    p.skip_ws();
    if p.peek() == Some(b'}') {
        p.pos += 1;
        p.skip_ws();
        return if p.pos == p.bytes.len() {
            Some(meta)
        } else {
            None
        };
    }

    loop {
        p.skip_ws();
        let key = p.parse_string()?;
        p.skip_ws();
        if p.peek() != Some(b':') {
            return None;
        }
        p.pos += 1;
        p.skip_ws();

        let interested = matches!(
            key.as_str(),
            "type" | "from" | "to" | "package" | "path" | "uri"
        );
        if interested && p.peek() == Some(b'"') {
            let val = p.parse_string()?;
            match key.as_str() {
                "type" => meta.msg_type = Some(val),
                "from" => meta.from = Some(val),
                "to" => meta.to = Some(val),
                "package" => meta.package = Some(val),
                "path" => meta.path = Some(val),
                "uri" => meta.uri = Some(val),
                _ => {}
            }
        } else {
            p.skip_value()?;
        }

        p.skip_ws();
        match p.peek() {
            Some(b',') => p.pos += 1,
            Some(b'}') => {
                p.pos += 1;
                p.skip_ws();
                return if p.pos == p.bytes.len() {
                    Some(meta)
                } else {
                    None
                };
            }
            _ => return None,
        }
    }
}

/// Encodes a JSON string literal including surrounding double quotes.
pub fn encode_string(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\u{08}' => out.push_str("\\b"),
            '\u{0C}' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => {
                use std::fmt::Write;
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

/// Builds a `sim-transport/1` `bye` frame for `from` and optional `package`.
pub fn encode_bye(from: &str, package: Option<&str>) -> Vec<u8> {
    let mut out = String::with_capacity(32 + from.len() + package.map_or(0, |p| p.len() + 14));
    out.push_str("{\"type\":\"bye\",\"from\":");
    out.push_str(&encode_string(from));
    if let Some(pkg) = package {
        out.push_str(",\"package\":");
        out.push_str(&encode_string(pkg));
    }
    out.push('}');
    out.into_bytes()
}

struct Parser<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Parser<'a> {
    fn new(s: &'a str) -> Self {
        Self {
            bytes: s.as_bytes(),
            pos: 0,
        }
    }

    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.pos).copied()
    }

    fn skip_ws(&mut self) {
        while let Some(b) = self.peek() {
            if matches!(b, b' ' | b'\t' | b'\r' | b'\n') {
                self.pos += 1;
            } else {
                break;
            }
        }
    }

    fn parse_string(&mut self) -> Option<String> {
        if self.peek() != Some(b'"') {
            return None;
        }
        self.pos += 1;
        let start = self.pos;
        let mut out: Option<String> = None;
        let mut chunk_start = start;

        while self.pos < self.bytes.len() {
            let b = self.bytes[self.pos];
            if b == b'"' {
                let tail = std::str::from_utf8(&self.bytes[chunk_start..self.pos]).ok()?;
                self.pos += 1;
                return match out {
                    Some(mut buf) => {
                        buf.push_str(tail);
                        Some(buf)
                    }
                    None => Some(tail.to_string()),
                };
            }
            if b < 0x20 {
                return None;
            }
            if b == b'\\' {
                let buf = out.get_or_insert_with(String::new);
                buf.push_str(std::str::from_utf8(&self.bytes[chunk_start..self.pos]).ok()?);
                self.pos += 1;
                let esc = *self.bytes.get(self.pos)?;
                self.pos += 1;
                match esc {
                    b'"' => buf.push('"'),
                    b'\\' => buf.push('\\'),
                    b'/' => buf.push('/'),
                    b'b' => buf.push('\u{08}'),
                    b'f' => buf.push('\u{0C}'),
                    b'n' => buf.push('\n'),
                    b'r' => buf.push('\r'),
                    b't' => buf.push('\t'),
                    b'u' => {
                        let code = self.parse_hex4()?;
                        if (0xD800..=0xDBFF).contains(&code) {
                            if self.bytes.get(self.pos..self.pos + 2) != Some(b"\\u") {
                                return None;
                            }
                            self.pos += 2;
                            let low = self.parse_hex4()?;
                            if !(0xDC00..=0xDFFF).contains(&low) {
                                return None;
                            }
                            let cp = 0x10000
                                + (((code as u32 - 0xD800) << 10) | (low as u32 - 0xDC00));
                            buf.push(char::from_u32(cp)?);
                        } else if (0xDC00..=0xDFFF).contains(&code) {
                            return None;
                        } else {
                            buf.push(char::from_u32(code as u32)?);
                        }
                    }
                    _ => return None,
                }
                chunk_start = self.pos;
            } else {
                self.pos += 1;
            }
        }
        None
    }

    fn parse_hex4(&mut self) -> Option<u16> {
        let slice = self.bytes.get(self.pos..self.pos + 4)?;
        let s = std::str::from_utf8(slice).ok()?;
        let val = u16::from_str_radix(s, 16).ok()?;
        self.pos += 4;
        Some(val)
    }

    fn skip_string(&mut self) -> Option<()> {
        if self.peek() != Some(b'"') {
            return None;
        }
        self.pos += 1;
        while self.pos < self.bytes.len() {
            let b = self.bytes[self.pos];
            if b == b'"' {
                self.pos += 1;
                return Some(());
            }
            if b < 0x20 {
                return None;
            }
            if b == b'\\' {
                self.pos += 1;
                let esc = *self.bytes.get(self.pos)?;
                self.pos += 1;
                if esc == b'u' {
                    self.parse_hex4()?;
                }
            } else {
                self.pos += 1;
            }
        }
        None
    }

    fn skip_value(&mut self) -> Option<()> {
        self.skip_ws();
        match self.peek()? {
            b'"' => self.skip_string(),
            b'{' => self.skip_object(),
            b'[' => self.skip_array(),
            b't' => self.expect_bytes(b"true"),
            b'f' => self.expect_bytes(b"false"),
            b'n' => self.expect_bytes(b"null"),
            b'-' | b'0'..=b'9' => self.skip_number(),
            _ => None,
        }
    }

    fn skip_object(&mut self) -> Option<()> {
        self.pos += 1; // '{'
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.pos += 1;
            return Some(());
        }
        loop {
            self.skip_ws();
            self.skip_string()?;
            self.skip_ws();
            if self.peek() != Some(b':') {
                return None;
            }
            self.pos += 1;
            self.skip_value()?;
            self.skip_ws();
            match self.peek() {
                Some(b',') => self.pos += 1,
                Some(b'}') => {
                    self.pos += 1;
                    return Some(());
                }
                _ => return None,
            }
        }
    }

    fn skip_array(&mut self) -> Option<()> {
        self.pos += 1; // '['
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.pos += 1;
            return Some(());
        }
        loop {
            self.skip_value()?;
            self.skip_ws();
            match self.peek() {
                Some(b',') => self.pos += 1,
                Some(b']') => {
                    self.pos += 1;
                    return Some(());
                }
                _ => return None,
            }
        }
    }

    fn expect_bytes(&mut self, lit: &[u8]) -> Option<()> {
        if self.bytes.get(self.pos..self.pos + lit.len()) == Some(lit) {
            self.pos += lit.len();
            Some(())
        } else {
            None
        }
    }

    fn skip_number(&mut self) -> Option<()> {
        if self.peek() == Some(b'-') {
            self.pos += 1;
        }
        match self.peek()? {
            b'0' => self.pos += 1,
            b'1'..=b'9' => {
                self.pos += 1;
                while matches!(self.peek(), Some(b'0'..=b'9')) {
                    self.pos += 1;
                }
            }
            _ => return None,
        }
        if self.peek() == Some(b'.') {
            self.pos += 1;
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return None;
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        if matches!(self.peek(), Some(b'e' | b'E')) {
            self.pos += 1;
            if matches!(self.peek(), Some(b'+' | b'-')) {
                self.pos += 1;
            }
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return None;
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.pos += 1;
            }
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_top_level_fields_and_ignores_nested_shadowing() {
        let frame = br#"{"type":"message","from":"phone-sim","nested":{"to":"wrong","type":"bye"},"to":"watch-sim","path":"/ping","data":[1,2,{"to":"also-wrong"}]}"#;
        let meta = parse_frame_meta(frame).expect("valid json");
        assert_eq!(meta.msg_type.as_deref(), Some("message"));
        assert_eq!(meta.from.as_deref(), Some("phone-sim"));
        assert_eq!(meta.to.as_deref(), Some("watch-sim"));
        assert_eq!(meta.path.as_deref(), Some("/ping"));
        assert_eq!(meta.package, None);
    }

    #[test]
    fn handles_escapes_and_surrogate_pairs() {
        let frame = br#"{"type":"hello","from":"node\"1\\a\n\uD83D\uDE00","package":"com.example"}"#;
        let meta = parse_frame_meta(frame).expect("valid json");
        assert_eq!(meta.from.as_deref(), Some("node\"1\\a\n\u{1F600}"));
        assert_eq!(meta.package.as_deref(), Some("com.example"));
    }

    #[test]
    fn ignores_non_string_to() {
        let frame = br#"{"type":"message","from":"a","to":123}"#;
        let meta = parse_frame_meta(frame).expect("valid json");
        assert_eq!(meta.to, None);
    }

    #[test]
    fn encodes_bye_with_escaping() {
        assert_eq!(
            String::from_utf8(encode_bye("phone-sim", Some("com.a"))).unwrap(),
            r#"{"type":"bye","from":"phone-sim","package":"com.a"}"#
        );
        assert_eq!(
            String::from_utf8(encode_bye("a\"b", None)).unwrap(),
            r#"{"type":"bye","from":"a\"b"}"#
        );
    }
}
