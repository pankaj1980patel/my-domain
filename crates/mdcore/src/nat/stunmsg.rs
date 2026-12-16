//! STUN message encoding and decoding (RFC 8489) with the pieces TURN
//! (RFC 8656) needs: long-term-credential MESSAGE-INTEGRITY, FINGERPRINT and
//! XOR addresses. Public so the test kit's fake TURN server speaks the same
//! wire format as the client.

use std::net::{IpAddr, Ipv4Addr, SocketAddr};

use hmac::{Hmac, Mac};
use sha1::Sha1;

pub const COOKIE: u32 = 0x2112_A442;
pub const HEADER: usize = 20;

// Methods + classes.
pub const ALLOCATE_REQ: u16 = 0x0003;
pub const ALLOCATE_OK: u16 = 0x0103;
pub const ALLOCATE_ERR: u16 = 0x0113;
pub const REFRESH_REQ: u16 = 0x0004;
pub const REFRESH_OK: u16 = 0x0104;
pub const REFRESH_ERR: u16 = 0x0114;
pub const PERMISSION_REQ: u16 = 0x0008;
pub const PERMISSION_OK: u16 = 0x0108;
pub const PERMISSION_ERR: u16 = 0x0118;
pub const SEND_IND: u16 = 0x0016;
pub const DATA_IND: u16 = 0x0017;

// Attributes.
pub const MAPPED_ADDRESS: u16 = 0x0001;
pub const USERNAME: u16 = 0x0006;
pub const MESSAGE_INTEGRITY: u16 = 0x0008;
pub const ERROR_CODE: u16 = 0x0009;
pub const LIFETIME: u16 = 0x000D;
pub const REALM: u16 = 0x0014;
pub const NONCE: u16 = 0x0015;
pub const XOR_PEER_ADDRESS: u16 = 0x0012;
pub const DATA: u16 = 0x0013;
pub const XOR_RELAYED_ADDRESS: u16 = 0x0016;
pub const REQUESTED_TRANSPORT: u16 = 0x0019;
pub const XOR_MAPPED_ADDRESS: u16 = 0x0020;
pub const FINGERPRINT: u16 = 0x8028;

type HmacSha1 = Hmac<Sha1>;

/// The long-term credential key: MD5(username ":" realm ":" password).
pub fn long_term_key(username: &str, realm: &str, password: &str) -> [u8; 16] {
    use md5::{Digest, Md5};
    let mut h = Md5::new();
    h.update(format!("{username}:{realm}:{password}").as_bytes());
    let out = h.finalize();
    let mut k = [0u8; 16];
    k.copy_from_slice(&out);
    k
}

/// Does this datagram look like a STUN message (first two bits zero, magic
/// cookie, length matching)? Used to demux TURN traffic from ICE/DTLS.
pub fn looks_like_stun(d: &[u8]) -> bool {
    d.len() >= HEADER
        && d[0] & 0xC0 == 0
        && d[4..8] == COOKIE.to_be_bytes()
        && (u16::from_be_bytes([d[2], d[3]]) as usize) + HEADER == d.len()
}

/// Builds one STUN message.
pub struct Builder {
    buf: Vec<u8>,
}

impl Builder {
    pub fn new(typ: u16, txid: [u8; 12]) -> Self {
        let mut buf = Vec::with_capacity(128);
        buf.extend_from_slice(&typ.to_be_bytes());
        buf.extend_from_slice(&0u16.to_be_bytes());
        buf.extend_from_slice(&COOKIE.to_be_bytes());
        buf.extend_from_slice(&txid);
        Builder { buf }
    }

    pub fn attr(mut self, t: u16, v: &[u8]) -> Self {
        self.buf.extend_from_slice(&t.to_be_bytes());
        self.buf.extend_from_slice(&(v.len() as u16).to_be_bytes());
        self.buf.extend_from_slice(v);
        while !self.buf.len().is_multiple_of(4) {
            self.buf.push(0);
        }
        self
    }

    pub fn xor_addr(self, t: u16, a: SocketAddr, txid: &[u8; 12]) -> Self {
        let v = encode_xor_addr(a, txid);
        self.attr(t, &v)
    }

    fn set_len(&mut self, body_len: usize) {
        self.buf[2..4].copy_from_slice(&(body_len as u16).to_be_bytes());
    }

    /// Finish: optional MESSAGE-INTEGRITY (with `key`) and FINGERPRINT.
    pub fn finish(mut self, key: Option<&[u8]>, fingerprint: bool) -> Vec<u8> {
        if let Some(key) = key {
            // The length covers the MI attribute itself (24 bytes) while
            // the HMAC runs over everything before it.
            let body = self.buf.len() - HEADER + 24;
            self.set_len(body);
            let mac = hmac_sha1(key, &self.buf);
            self.buf.extend_from_slice(&MESSAGE_INTEGRITY.to_be_bytes());
            self.buf.extend_from_slice(&20u16.to_be_bytes());
            self.buf.extend_from_slice(&mac);
        }
        if fingerprint {
            let body = self.buf.len() - HEADER + 8;
            self.set_len(body);
            let crc = crc32fast::hash(&self.buf) ^ 0x5354_554E;
            self.buf.extend_from_slice(&FINGERPRINT.to_be_bytes());
            self.buf.extend_from_slice(&4u16.to_be_bytes());
            self.buf.extend_from_slice(&crc.to_be_bytes());
        }
        let body = self.buf.len() - HEADER;
        self.set_len(body);
        self.buf
    }
}

fn hmac_sha1(key: &[u8], data: &[u8]) -> [u8; 20] {
    // HMAC takes any key length, so this can't fail.
    let mut m = match HmacSha1::new_from_slice(key) {
        Ok(m) => m,
        Err(_) => return [0; 20],
    };
    m.update(data);
    m.finalize().into_bytes().into()
}

/// A decoded STUN message.
pub struct Parsed {
    pub typ: u16,
    pub txid: [u8; 12],
    pub attrs: Vec<(u16, Vec<u8>)>,
    raw: Vec<u8>,
    /// Offset of the MESSAGE-INTEGRITY attribute header, when present.
    mi_at: Option<usize>,
}

impl Parsed {
    pub fn parse(d: &[u8]) -> Option<Parsed> {
        if !looks_like_stun(d) {
            return None;
        }
        let typ = u16::from_be_bytes([d[0], d[1]]);
        let mut txid = [0u8; 12];
        txid.copy_from_slice(&d[8..20]);
        let mut attrs = Vec::new();
        let mut mi_at = None;
        let mut i = HEADER;
        while i + 4 <= d.len() {
            let t = u16::from_be_bytes([d[i], d[i + 1]]);
            let l = u16::from_be_bytes([d[i + 2], d[i + 3]]) as usize;
            if i + 4 + l > d.len() {
                return None;
            }
            if t == MESSAGE_INTEGRITY && mi_at.is_none() {
                mi_at = Some(i);
            }
            attrs.push((t, d[i + 4..i + 4 + l].to_vec()));
            i += 4 + l + (4 - l % 4) % 4;
        }
        Some(Parsed {
            typ,
            txid,
            attrs,
            raw: d.to_vec(),
            mi_at,
        })
    }

    pub fn get(&self, t: u16) -> Option<&[u8]> {
        self.attrs
            .iter()
            .find(|(a, _)| *a == t)
            .map(|(_, v)| v.as_slice())
    }

    pub fn text(&self, t: u16) -> Option<String> {
        self.get(t).map(|v| String::from_utf8_lossy(v).into_owned())
    }

    pub fn u32(&self, t: u16) -> Option<u32> {
        let v = self.get(t)?;
        Some(u32::from_be_bytes(v.get(..4)?.try_into().ok()?))
    }

    /// The numeric code of an ERROR-CODE attribute (e.g. 401, 438).
    pub fn error_code(&self) -> Option<u16> {
        let v = self.get(ERROR_CODE)?;
        if v.len() < 4 {
            return None;
        }
        Some(u16::from(v[2] & 7) * 100 + u16::from(v[3]))
    }

    pub fn xor_addr(&self, t: u16) -> Option<SocketAddr> {
        decode_xor_addr(self.get(t)?, &self.txid)
    }

    /// Does the MESSAGE-INTEGRITY attribute check out under `key`?
    pub fn integrity_ok(&self, key: &[u8]) -> bool {
        let Some(at) = self.mi_at else {
            return false;
        };
        let Some(got) = self.get(MESSAGE_INTEGRITY) else {
            return false;
        };
        let mut prefix = self.raw[..at].to_vec();
        let body = (at - HEADER + 24) as u16;
        prefix[2..4].copy_from_slice(&body.to_be_bytes());
        let want = hmac_sha1(key, &prefix);
        got.len() == 20 && got.iter().zip(want).fold(0u8, |d, (a, b)| d | (a ^ b)) == 0
    }

    /// Does the FINGERPRINT (when there is one) match? `true` if absent.
    pub fn fingerprint_ok(&self) -> bool {
        let Some(got) = self.get(FINGERPRINT) else {
            return true;
        };
        // FINGERPRINT is the last attribute: 8 bytes.
        let at = self.raw.len() - 8;
        let crc = crc32fast::hash(&self.raw[..at]) ^ 0x5354_554E;
        got == crc.to_be_bytes()
    }
}

pub fn encode_xor_addr(a: SocketAddr, _txid: &[u8; 12]) -> Vec<u8> {
    let SocketAddr::V4(v4) = a else {
        // IPv6 isn't used (the relay is IPv4); encode as unspecified v4.
        return encode_xor_addr(
            SocketAddr::new(Ipv4Addr::UNSPECIFIED.into(), a.port()),
            _txid,
        );
    };
    let c = COOKIE.to_be_bytes();
    let mut v = vec![0u8, 0x01];
    v.extend_from_slice(&(v4.port() ^ (COOKIE >> 16) as u16).to_be_bytes());
    for (i, b) in v4.ip().octets().iter().enumerate() {
        v.push(b ^ c[i]);
    }
    v
}

/// IPv4 only; anything else gives `None`.
pub fn decode_xor_addr(v: &[u8], _txid: &[u8; 12]) -> Option<SocketAddr> {
    if v.len() < 8 || v[1] != 0x01 {
        return None;
    }
    let c = COOKIE.to_be_bytes();
    let port = u16::from_be_bytes([v[2], v[3]]) ^ (COOKIE >> 16) as u16;
    let ip = Ipv4Addr::new(v[4] ^ c[0], v[5] ^ c[1], v[6] ^ c[2], v[7] ^ c[3]);
    Some(SocketAddr::new(IpAddr::V4(ip), port))
}

/// ERROR-CODE attribute value for `code` with a short reason.
pub fn error_attr(code: u16, reason: &str) -> Vec<u8> {
    let mut v = vec![0, 0, (code / 100) as u8, (code % 100) as u8];
    v.extend_from_slice(reason.as_bytes());
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn integrity_and_fingerprint_round_trip() {
        let key = long_term_key("user", "realm", "pass");
        let txid = [7u8; 12];
        let m = Builder::new(ALLOCATE_REQ, txid)
            .attr(USERNAME, b"user")
            .attr(REALM, b"realm")
            .finish(Some(&key), true);
        assert!(looks_like_stun(&m));
        let p = Parsed::parse(&m).unwrap();
        assert!(p.integrity_ok(&key));
        assert!(!p.integrity_ok(&long_term_key("user", "realm", "other")));
        assert!(p.fingerprint_ok());
        assert_eq!(p.text(USERNAME).as_deref(), Some("user"));
        // A flipped byte breaks both.
        let mut bad = m.clone();
        bad[HEADER + 5] ^= 1;
        let p = Parsed::parse(&bad).unwrap();
        assert!(!p.integrity_ok(&key));
        assert!(!p.fingerprint_ok());
    }

    /// Values computed independently with Python's hashlib/hmac/zlib from
    /// the RFC 8489 algorithm (key = MD5("user:realm:pass"); HMAC-SHA1 over
    /// the message with the length including the MI attribute; CRC-32 XOR
    /// 0x5354554e with the length including FINGERPRINT).
    #[test]
    fn matches_an_independent_implementation() {
        let key = long_term_key("user", "realm", "pass");
        assert_eq!(hex(&key), "8493fbc53ba582fb4c044c456bdc40eb");
        let m = Builder::new(ALLOCATE_REQ, [1u8; 12])
            .attr(USERNAME, b"user")
            .attr(REALM, b"realm")
            .finish(Some(&key), true);
        assert_eq!(hex(&m), "000300342112a4420101010101010101010101010006000475736572001400057265616c6d000000000800143ace09d435757ad0a45aeee111933209cb71b64c80280004bd012ce7");
    }

    fn hex(b: &[u8]) -> String {
        b.iter().map(|x| format!("{x:02x}")).collect()
    }

    #[test]
    fn xor_address_round_trips() {
        let a: SocketAddr = "203.0.113.9:49152".parse().unwrap();
        let t = [0u8; 12];
        assert_eq!(decode_xor_addr(&encode_xor_addr(a, &t), &t), Some(a));
    }
}
