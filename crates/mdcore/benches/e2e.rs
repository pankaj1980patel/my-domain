//! End-to-end benchmark: two real engines on loopback (real sockets, QUIC,
//! crypto, threads). Measures what a user feels and what the OS bills:
//! message latency, file throughput, idle CPU of the background loops, and
//! memory growth under sustained messaging.
//!
//! Run: `cargo bench -p mdcore --bench e2e` (custom harness, prints a table).

#![allow(clippy::unwrap_used)]

use std::time::{Duration, Instant};

use md_testkit::TestNode;
use mdcore::CoreEvent;

/// (user+sys CPU seconds, RSS KiB) of this process, via `ps`.
fn proc_stats() -> (f64, u64) {
    let pid = std::process::id().to_string();
    let out = std::process::Command::new("ps")
        .args(["-o", "time=,rss=", "-p", &pid])
        .output()
        .unwrap();
    let s = String::from_utf8_lossy(&out.stdout);
    let mut it = s.split_whitespace();
    let time = it.next().unwrap_or("0:0");
    let rss: u64 = it.next().unwrap_or("0").parse().unwrap_or(0);
    // [[h:]m:]s(.frac)
    let secs = time
        .split(':')
        .fold(0.0, |acc, p| acc * 60.0 + p.parse::<f64>().unwrap_or(0.0));
    (secs, rss)
}

fn pct(v: &mut [f64], p: f64) -> f64 {
    v.sort_by(|a, b| a.partial_cmp(b).unwrap());
    v[((v.len() as f64 - 1.0) * p).round() as usize]
}

fn main() {
    // `cargo bench` passes `--bench`; ignore args.
    let a = TestNode::start("bench-a");
    let b = TestNode::start("bench-b");
    TestNode::pair(&a, &b);

    // --- connect: first send dials the link -------------------------------
    let t = Instant::now();
    let proto = a.engine.send(&b.node_id(), "warmup").unwrap();
    b.sink.wait_for_message("warmup");
    println!(
        "first message (incl. link setup) over {proto}: {:.1} ms",
        t.elapsed().as_secs_f64() * 1e3
    );

    // --- one-way message latency ------------------------------------------
    let n = 500;
    let mut lat = Vec::with_capacity(n);
    for i in 0..n {
        let text = format!("lat-{i}");
        let t = Instant::now();
        a.engine.send(&b.node_id(), &text).unwrap();
        b.sink.wait_for_message(&text);
        lat.push(t.elapsed().as_secs_f64() * 1e3);
    }
    let mean = lat.iter().sum::<f64>() / n as f64;
    println!(
        "message latency (n={n}): mean {mean:.2} ms  p50 {:.2}  p95 {:.2}  p99 {:.2}  max {:.2}",
        pct(&mut lat, 0.5),
        pct(&mut lat, 0.95),
        pct(&mut lat, 0.99),
        pct(&mut lat, 1.0)
    );

    // --- message burst throughput -----------------------------------------
    let burst = 2000;
    let t = Instant::now();
    for i in 0..burst {
        a.engine.send(&b.node_id(), &format!("burst-{i}")).unwrap();
    }
    b.sink.wait_for_message(&format!("burst-{}", burst - 1));
    let dt = t.elapsed().as_secs_f64();
    println!(
        "message burst: {burst} msgs in {:.2} s = {:.0} msg/s",
        dt,
        burst as f64 / dt
    );

    // --- file throughput ---------------------------------------------------
    let dir = std::env::temp_dir().join(format!("md-bench-e2e-{}", std::process::id()));
    let (src, dst) = (dir.join("src"), dir.join("dst"));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&src).unwrap();
    std::fs::create_dir_all(&dst).unwrap();
    b.engine.set_download_dir(dst.to_str().unwrap());
    for mb in [1usize, 16, 64] {
        let data: Vec<u8> = (0..mb * 1024 * 1024)
            .map(|i| (i * 31 + i / 997) as u8)
            .collect();
        let path = src.join(format!("f{mb}.bin"));
        std::fs::write(&path, &data).unwrap();
        let (cpu0, _) = proc_stats();
        let t = Instant::now();
        let id = a
            .engine
            .send_file(&b.node_id(), path.to_str().unwrap())
            .unwrap();
        let got = b.sink.wait_until(Duration::from_secs(300), |e| match e {
            CoreEvent::FileReceived { id: g, path, .. } if *g == id => Some(path.clone()),
            _ => None,
        });
        let dt = t.elapsed().as_secs_f64();
        let (cpu1, _) = proc_stats();
        match got {
            Some(p) => {
                let ok = std::fs::read(&p).map(|d| d == data).unwrap_or(false);
                println!(
                    "file {mb:>3} MiB: {:.2} s = {:.1} MiB/s, CPU {:.2} s ({:.0}% of one core), intact={ok}",
                    dt, mb as f64 / dt, cpu1 - cpu0, (cpu1 - cpu0) / dt * 100.0
                );
                let _ = std::fs::remove_file(p);
            }
            None => println!("file {mb:>3} MiB: TIMED OUT after {dt:.0} s"),
        }
        let _ = std::fs::remove_file(&path);
    }
    let _ = std::fs::remove_dir_all(&dir);

    // --- memory growth under sustained messaging ---------------------------
    let (_, rss0) = proc_stats();
    let rounds = 10_000;
    for i in 0..rounds {
        a.engine.send(&b.node_id(), &format!("mem-{i}")).unwrap();
        if i % 500 == 499 {
            b.sink.wait_for_message(&format!("mem-{i}"));
        }
    }
    b.sink.wait_for_message(&format!("mem-{}", rounds - 1));
    std::thread::sleep(Duration::from_secs(2));
    let (_, rss1) = proc_stats();
    let events = a.sink.all().len() + b.sink.all().len();
    println!(
        "RSS after {rounds} more msgs: {} -> {} KiB (+{} KiB; test sinks hold {events} events)",
        rss0,
        rss1,
        rss1 as i64 - rss0 as i64
    );

    // --- idle CPU: two linked engines doing nothing -----------------------
    let idle = Duration::from_secs(60);
    let (cpu0, _) = proc_stats();
    std::thread::sleep(idle);
    let (cpu1, rss2) = proc_stats();
    println!(
        "idle 2 engines for {}s: CPU {:.3} s = {:.2}% of one core; RSS {} KiB",
        idle.as_secs(),
        cpu1 - cpu0,
        (cpu1 - cpu0) / idle.as_secs_f64() * 100.0,
        rss2
    );
    let threads = std::process::Command::new("ps")
        .args(["-M", "-p", &std::process::id().to_string()])
        .output()
        .map(|o| {
            String::from_utf8_lossy(&o.stdout)
                .lines()
                .count()
                .saturating_sub(1)
        })
        .unwrap_or(0);
    println!("threads in process (2 engines): {threads}");
}
