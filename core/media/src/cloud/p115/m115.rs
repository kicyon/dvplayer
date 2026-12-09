//! 115 的 `m115` 加密封包（`proapi.115.com/app/chrome/downurl`）。
//!
//! 这不是标准协议，115 官方客户端内置了一对固定密钥：
//! - 请求：`base64(RSA_PUBLIC(16 字节 0 前缀 || payload))`，payload 先与固定的
//!   4 字节密钥做 115 自己的对齐 XOR、整体反转，再与固定 12 字节流 XOR；
//! - 响应：服务端用私钥加密，客户端用同一把公钥指数解开；中间的 12 字节流
//!   改为从响应里的 16 字节前缀派生，最后再用固定的 4 字节密钥 XOR。
//! 所以 `seal` / `unseal` 不是互逆函数，必须分开实现。
//!
//! 算法、固定密钥、RSA 模数与官方客户端测试向量转写自：
//! - SheltonZhu/115driver（MIT，`pkg/crypto/m115`）；
//! - dydydd/driver115（crates.io 标 MIT，仓库暂无 LICENSE 文件；只取算法事实
//!   与 p115cipher 的官方测试向量，未复制其代码）。
//!
//! 加密是确定性的（固定密钥 + 固定 `0x02` PKCS#1 填充），与官方客户端一致，
//! 因此可以用固定向量做回归测试。RSA 只做公钥指数运算，没有私钥参与。

use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use num_bigint::BigUint;
use std::fmt;
use std::sync::LazyLock;

/// 115 的 Web/App 接口公钥（1024-bit，指数 65537）。
const MODULUS_HEX: &str = concat!(
    "8686980c0f5a24c4b9d43020cd2c22703ff3f450756529058b1cf88f09b86021",
    "36477198a6e2683149659bd122c33592fdb5ad47944ad1ea4d36c6b172aad633",
    "8c3bb6ac6227502d010993ac967d1aef00f0c8e038de2e4d3bc2ec368af2e9f1",
    "0a6f1eda4f7262f136420c07c331b871bf139f74f3010e3c4fe57df3afb71683",
);

const EXPONENT: u32 = 0x10001;
/// RSA 1024-bit 单块字节数。
const BLOCK_SIZE: usize = 128;
/// PKCS#1 v1.5 填充开销：0x00 0x02 || 随机非零 || 0x00。
const PADDING_OVERHEAD: usize = 11;
const PREFIX_SIZE: usize = 16;

/// 明文 XOR 用的固定 4 字节密钥（官方客户端 `RSA_KEY`）。
const CLIENT_KEY: [u8; 4] = [0x8d, 0xa5, 0xa5, 0x8d];
/// 16 字节前缀之后 XOR 用的固定 12 字节流（`G_KEY_L`）。
const CLIENT_STREAM: [u8; 12] = [
    0x78, 0x06, 0xad, 0x4c, 0x33, 0x86, 0x5d, 0x18, 0x4c, 0x01, 0x3f, 0x46,
];

/// 144 字节的派生表（`G_KTS`）。
const DERIVE_TABLE: [u8; 144] = [
    0xf0, 0xe5, 0x69, 0xae, 0xbf, 0xdc, 0xbf, 0x8a, 0x1a, 0x45, 0xe8, 0xbe, 0x7d, 0xa6, 0x73,
    0xb8, 0xde, 0x8f, 0xe7, 0xc4, 0x45, 0xda, 0x86, 0xc4, 0x9b, 0x64, 0x8b, 0x14, 0x6a, 0xb4,
    0xf1, 0xaa, 0x38, 0x01, 0x35, 0x9e, 0x26, 0x69, 0x2c, 0x86, 0x00, 0x6b, 0x4f, 0xa5, 0x36,
    0x34, 0x62, 0xa6, 0x2a, 0x96, 0x68, 0x18, 0xf2, 0x4a, 0xfd, 0xbd, 0x6b, 0x97, 0x8f, 0x4d,
    0x8f, 0x89, 0x13, 0xb7, 0x6c, 0x8e, 0x93, 0xed, 0x0e, 0x0d, 0x48, 0x3e, 0xd7, 0x2f, 0x88,
    0xd8, 0xfe, 0xfe, 0x7e, 0x86, 0x50, 0x95, 0x4f, 0xd1, 0xeb, 0x83, 0x26, 0x34, 0xdb, 0x66,
    0x7b, 0x9c, 0x7e, 0x9d, 0x7a, 0x81, 0x32, 0xea, 0xb6, 0x33, 0xde, 0x3a, 0xa9, 0x59, 0x34,
    0x66, 0x3b, 0xaa, 0xba, 0x81, 0x60, 0x48, 0xb9, 0xd5, 0x81, 0x9c, 0xf8, 0x6c, 0x84, 0x77,
    0xff, 0x54, 0x78, 0x26, 0x5f, 0xbe, 0xe8, 0x1e, 0x36, 0x9f, 0x34, 0x80, 0x5c, 0x45, 0x2c,
    0x9b, 0x76, 0xd5, 0x1b, 0x8f, 0xcc, 0xc3, 0xb8, 0xf5,
];

static MODULUS: LazyLock<BigUint> = LazyLock::new(|| {
    BigUint::parse_bytes(MODULUS_HEX.as_bytes(), 16)
        .expect("115 m115 RSA 模数是编译期常量，必须是合法十六进制")
});
static EXP: LazyLock<BigUint> = LazyLock::new(|| BigUint::from(EXPONENT));

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct M115Error(&'static str);

impl fmt::Display for M115Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for M115Error {}

/// 封装请求体。输出是确定的：同一明文永远得到同一密文（与官方客户端一致）。
pub(crate) fn seal(plain: &[u8]) -> String {
    let mut payload = plain.to_vec();
    xor_transform(&mut payload, &CLIENT_KEY);
    payload.reverse();
    xor_transform(&mut payload, &CLIENT_STREAM);
    let mut buffer = vec![0u8; PREFIX_SIZE];
    buffer.extend_from_slice(&payload);
    STANDARD.encode(rsa_public_encrypt(&buffer))
}

/// 解开响应封包。
pub(crate) fn unseal(cipher: &str) -> Result<Vec<u8>, M115Error> {
    let raw = STANDARD
        .decode(cipher.trim())
        .map_err(|_| M115Error("115 加密封包不是合法 base64"))?;
    if raw.is_empty() || raw.len() % BLOCK_SIZE != 0 {
        return Err(M115Error("115 加密封包长度不是模数的整数倍"));
    }
    let plain = rsa_public_decrypt(&raw);
    if plain.len() < PREFIX_SIZE {
        return Err(M115Error("115 加密封包长度不足"));
    }
    let (prefix, payload) = plain.split_at(PREFIX_SIZE);
    let mut payload = payload.to_vec();
    xor_transform(&mut payload, &derive_key(prefix, 12));
    payload.reverse();
    xor_transform(&mut payload, &CLIENT_KEY);
    Ok(payload)
}

fn derive_key(seed: &[u8], size: usize) -> Vec<u8> {
    let mut key = vec![0u8; size];
    for (index, slot) in key.iter_mut().enumerate() {
        *slot = seed[index % seed.len()].wrapping_add(DERIVE_TABLE[size * index]);
        *slot ^= DERIVE_TABLE[size * (size - index - 1)];
    }
    key
}

/// 115 的 XOR：先处理 `len & 3` 个字节，之后按密钥长度对齐分块。
fn xor_transform(data: &mut [u8], key: &[u8]) {
    let length = data.len();
    let modulo = length % 4;
    for index in 0..modulo {
        data[index] ^= key[index % key.len()];
    }
    for index in modulo..length {
        data[index] ^= key[(index - modulo) % key.len()];
    }
}

fn rsa_public_encrypt(input: &[u8]) -> Vec<u8> {
    let modulus = &*MODULUS;
    let exponent = &*EXP;
    let block_payload = BLOCK_SIZE - PADDING_OVERHEAD;
    let mut output = Vec::with_capacity((input.len() / block_payload + 1) * BLOCK_SIZE);
    for chunk in input.chunks(block_payload) {
        let mut block = [0u8; BLOCK_SIZE];
        block[0] = 0;
        block[1] = 2;
        let padding = BLOCK_SIZE - 3 - chunk.len();
        // 官方客户端固定用 0x02 填充，密文因此可复现。
        block[2..2 + padding].fill(0x02);
        block[2 + padding] = 0;
        block[3 + padding..].copy_from_slice(chunk);
        let cipher = BigUint::from_bytes_be(&block).modpow(exponent, modulus);
        let bytes = cipher.to_bytes_be();
        output.resize(output.len() + BLOCK_SIZE - bytes.len(), 0);
        output.extend_from_slice(&bytes);
    }
    output
}

/// 115 的「解密」：用公钥做模幂，再跳到第一个 0 字节之后。
///
/// 不是标准 PKCS#1 解填充，115 客户端就是按这个语义做的；照抄其行为
/// （p115cipher `rsa_decrypt_with_pubkey` / driver115 `rsa_decrypt`）。
fn rsa_public_decrypt(input: &[u8]) -> Vec<u8> {
    let modulus = &*MODULUS;
    let exponent = &*EXP;
    let mut output = Vec::with_capacity(input.len());
    for chunk in input.chunks(BLOCK_SIZE) {
        let message = BigUint::from_bytes_be(chunk);
        let plain = message.modpow(exponent, modulus).to_bytes_be();
        let start = plain
            .iter()
            .enumerate()
            .find(|(index, byte)| **byte == 0 && *index != 0)
            .map(|(index, _)| index + 1)
            .unwrap_or(0);
        output.extend_from_slice(&plain[start..]);
    }
    output
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 官方客户端（p115cipher）对 `{"pickcode":"abc"}` 的封包结果。
    /// 来源：driver115 0.2.2 的 `与官方客户端封出来的密文一致` 测试。
    const OFFICIAL_SEAL: &str = "Yh9WU41Eh1K3HugApZGRhPhHYaf1qR/J8G/Lmlz7KXV9OhleWQZMdaIX4MxGZUjJBbHjOxSEzRk3EV8sMREIcin//zKOpbYmn78rkZkT1wwMHR8BQ4v5E5jL7eLMhcO+DpgjQ86V54m0dEi5zZaKV9i2JMsHbvBshK6RhjwQKCQ=";

    /// 独立 Python 实现（`pow(c, e, n)` + 同样的 XOR）解出的已知答案。
    const CRAFTED_CIPHER: &str = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAM=";
    const CRAFTED_PLAIN_HEX: &str = "ac239448c0f6a9c54984c072eec2fa62db007db0f3a8fbe044cba5b64ca1a6fc49315e380512c552326cb98ba036e5c37ca9438889";

    #[test]
    fn seal_matches_official_client_vector() {
        assert_eq!(seal(br#"{"pickcode":"abc"}"#), OFFICIAL_SEAL);
    }

    #[test]
    fn seal_chunks_long_payloads_by_modulus_width() {
        let cipher = seal(&vec![b'a'; 300]);
        assert_eq!(
            STANDARD.decode(cipher).unwrap().len(),
            3 * BLOCK_SIZE
        );
    }

    #[test]
    fn unseal_matches_independent_known_answer() {
        let plain = unseal(CRAFTED_CIPHER).unwrap();
        let expected: Vec<u8> = (0..CRAFTED_PLAIN_HEX.len())
            .step_by(2)
            .map(|index| u8::from_str_radix(&CRAFTED_PLAIN_HEX[index..index + 2], 16).unwrap())
            .collect();
        assert_eq!(plain, expected);
    }

    #[test]
    fn payload_pipeline_roundtrips() {
        let plain = br#"{"pickcode":"fixture"}"#;
        let encoded = encode_payload_for_tests(plain);
        assert_eq!(server_decode_payload(&encoded), plain);

        let prefix = [0u8; PREFIX_SIZE];
        let response = server_encode_payload(plain, &prefix);
        let mut joined = prefix.to_vec();
        joined.extend_from_slice(&response);
        assert_eq!(client_decode_payload(&joined), plain);
    }

    #[test]
    fn derive_key_matches_reference_vectors() {
        let seed: Vec<u8> = (0..16).collect();
        assert_eq!(derive_key(&seed, 4), vec![0x8d, 0xda, 0xa3, 0x70]);
        assert_eq!(
            derive_key(&seed, 12),
            vec![
                0xac, 0x81, 0x27, 0x1b, 0xc5, 0x43, 0x52, 0xd8, 0x1c, 0x58, 0x74, 0x97
            ]
        );
    }

    #[test]
    fn rejects_bad_base64_and_partial_blocks() {
        assert!(unseal("not base64!!").is_err());
        assert!(unseal(&STANDARD.encode([0u8; 8])).is_err());
        assert!(unseal("").is_err());
    }

    fn encode_payload_for_tests(plain: &[u8]) -> Vec<u8> {
        let mut payload = plain.to_vec();
        xor_transform(&mut payload, &CLIENT_KEY);
        payload.reverse();
        xor_transform(&mut payload, &CLIENT_STREAM);
        payload
    }

    fn server_decode_payload(encoded: &[u8]) -> Vec<u8> {
        let mut payload = encoded.to_vec();
        xor_transform(&mut payload, &CLIENT_STREAM);
        payload.reverse();
        xor_transform(&mut payload, &CLIENT_KEY);
        payload
    }

    fn server_encode_payload(plain: &[u8], prefix: &[u8; PREFIX_SIZE]) -> Vec<u8> {
        let mut payload = plain.to_vec();
        xor_transform(&mut payload, &CLIENT_KEY);
        payload.reverse();
        xor_transform(&mut payload, &derive_key(prefix, 12));
        payload
    }

    fn client_decode_payload(joined: &[u8]) -> Vec<u8> {
        let (prefix, payload) = joined.split_at(PREFIX_SIZE);
        let mut payload = payload.to_vec();
        xor_transform(&mut payload, &derive_key(prefix, 12));
        payload.reverse();
        xor_transform(&mut payload, &CLIENT_KEY);
        payload
    }
}
