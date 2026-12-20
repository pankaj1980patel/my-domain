//! Micro-benchmarks for the hot paths every message and media frame takes:
//! frame encode/decode, the AEAD (raw `seal`/`open` for media, the JSON
//! envelope for control), device-key signatures, the passphrase KDF and the
//! file-backed kv store. Run: `cargo bench -p mdcore --bench core`.

#![allow(clippy::unwrap_used)]

use criterion::{black_box, criterion_group, criterion_main, BenchmarkId, Criterion, Throughput};
use mdcore::crypto;
use mdcore::device_key::DeviceKey;
use mdcore::kv::FileKv;
use mdcore::transport::envelope;
use mdcore::wire::frame::Frame;

/// Payload sizes: a control message, a typical audio packet, a QUIC-sized
/// datagram, a video key frame chunk, a file chunk.
const SIZES: [usize; 5] = [64, 256, 1200, 16 * 1024, 256 * 1024];

fn frames(c: &mut Criterion) {
    let mut g = c.benchmark_group("frame");
    for &n in &SIZES {
        let f = Frame {
            service: 3,
            channel: 7,
            flags: 1,
            seq: 42,
            payload: vec![0xAB; n],
        };
        let bytes = f.encode();
        g.throughput(Throughput::Bytes(n as u64));
        g.bench_with_input(BenchmarkId::new("encode", n), &f, |b, f| {
            b.iter(|| black_box(f.encode()))
        });
        g.bench_with_input(BenchmarkId::new("decode", n), &bytes, |b, x| {
            b.iter(|| black_box(Frame::decode(x)))
        });
    }
    g.finish();
}

fn aead(c: &mut Criterion) {
    let key = [7u8; 32];
    let aad = b"media aad";
    let mut g = c.benchmark_group("crypto_raw");
    for &n in &SIZES {
        let pt = vec![0x5Au8; n];
        let sealed = crypto::seal(&key, aad, &pt).unwrap();
        g.throughput(Throughput::Bytes(n as u64));
        g.bench_with_input(BenchmarkId::new("seal", n), &pt, |b, p| {
            b.iter(|| black_box(crypto::seal(&key, aad, p)))
        });
        g.bench_with_input(BenchmarkId::new("open", n), &sealed, |b, s| {
            b.iter(|| black_box(crypto::open(&key, aad, s)))
        });
    }
    g.finish();

    // The JSON/base64 envelope control messages and relayed frames use.
    let mut g = c.benchmark_group("envelope");
    for &n in &SIZES {
        let pt = vec![0x5Au8; n];
        let env = envelope::seal(&key, "node-a", "node-b", &pt).unwrap();
        let json = serde_json::to_string(&env).unwrap();
        g.throughput(Throughput::Bytes(n as u64));
        g.bench_with_input(BenchmarkId::new("seal+json", n), &pt, |b, p| {
            b.iter(|| {
                let e = envelope::seal(&key, "node-a", "node-b", p).unwrap();
                black_box(serde_json::to_string(&e).unwrap())
            })
        });
        g.bench_with_input(BenchmarkId::new("json+open", n), &json, |b, j| {
            b.iter(|| {
                let e: mdcore::model::Envelope = serde_json::from_str(j).unwrap();
                black_box(envelope::open(&key, &e))
            })
        });
    }
    g.finish();
}

fn signatures(c: &mut Criterion) {
    let dk = DeviceKey::ephemeral();
    let pk = dk.public();
    let key = [7u8; 32];
    let mut env = envelope::seal(&key, "node-a", "node-b", &[1u8; 256]).unwrap();
    envelope::sign(&mut env, &dk, false);
    let mut g = c.benchmark_group("device_key");
    g.bench_function("sign_envelope_256B", |b| {
        b.iter(|| {
            let mut e = env.clone();
            envelope::sign(&mut e, &dk, false);
            black_box(e)
        })
    });
    g.bench_function("verify_envelope_256B", |b| {
        b.iter(|| black_box(envelope::signature_ok(&env, &pk)))
    });
    g.finish();
}

fn kdf(c: &mut Criterion) {
    let mut g = c.benchmark_group("kdf");
    g.sample_size(10);
    g.bench_function("argon2_derive_key", |b| {
        b.iter(|| black_box(crypto::derive_key("correct horse battery", "bench-user")))
    });
    g.finish();
}

/// The kv store re-reads and re-parses the whole JSON file on every get/set;
/// cost grows with the file, so measure at realistic sizes.
fn kv(c: &mut Criterion) {
    let mut g = c.benchmark_group("kv");
    for &entries in &[10usize, 200, 2000] {
        let dir =
            std::env::temp_dir().join(format!("md-bench-kv-{entries}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let store = FileKv::in_dir(&dir);
        let blob = "x".repeat(200);
        for i in 0..entries {
            store.set(&format!("k{i}"), &blob).unwrap();
        }
        g.bench_with_input(BenchmarkId::new("get", entries), &store, |b, s| {
            b.iter(|| black_box(s.get("k1")))
        });
        g.bench_with_input(BenchmarkId::new("set", entries), &store, |b, s| {
            b.iter(|| s.set("k1", &blob).unwrap())
        });
        let _ = std::fs::remove_dir_all(&dir);
    }
    g.finish();
}

criterion_group!(benches, frames, aead, signatures, kdf, kv);
criterion_main!(benches);
