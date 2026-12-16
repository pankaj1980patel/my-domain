//! WebRTC data-channel rung via `str0m` (sans-IO, pure-Rust crypto). The final
//! fallback when even UDP punch fails. Each connection is one `Rtc` + one
//! dedicated `UdpSocket`, driven by a thread that runs the canonical str0m loop.
//! On `ChannelOpen` we register the peer in `ws_conns` with an outgoing sender —
//! so the rest of the engine (send_payload, send_control_to, the green dot)
//! treats it exactly like a WebSocket. The app's encrypted `WsFrame::Msg` rides
//! the channel verbatim; str0m's DTLS is just transport security underneath.

use std::net::UdpSocket;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Once;
use std::time::{Duration, Instant};

use str0m::change::{SdpAnswer, SdpOffer, SdpPendingOffer};
use str0m::channel::ChannelId;
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, Input, Output, Rtc};

use crate::engine::NetCtx;
use crate::model::WsFrame;
use crate::nat::stun::stun_binding;
use crate::nat::turn::{self, TurnClient, TurnCredentials};
use crate::platform::Platform;

use super::{drop_live, handle_incoming, mark_live, TransportKind};

static RTC_CONN_SEQ: AtomicU64 = AtomicU64::new(2_000_000);
static CRYPTO_INIT: Once = Once::new();

fn ensure_crypto() {
    CRYPTO_INIT.call_once(|| {
        str0m::crypto::from_feature_flags().install_process_default();
    });
}

/// The connection's UDP socket and, when a TURN relay was set up for it, the
/// allocation that shares the socket.
pub struct RtcIo {
    socket: UdpSocket,
    turn: Option<TurnClient>,
}

/// Relay credentials for this connection, if there are any to use: fixed
/// ones from the config, else the server's (`GET /turn/credentials`, which
/// has none unless Cloudflare TURN is set up there and under budget).
/// Called only when the WebRTC rung runs, after the direct rungs.
pub fn turn_credentials<P: Platform>(ctx: &NetCtx<P>) -> Option<TurnCredentials> {
    if !ctx.config.turn {
        return None;
    }
    if let Some(c) = &ctx.config.turn_credentials {
        return Some(c.clone());
    }
    let url = ctx.server_url.lock().clone()?;
    let token = ctx.token.lock().clone()?;
    let node_id = ctx.identity.lock().node_id.clone();
    crate::registry::turn_credentials_cached(&url, &token, &node_id)
}

/// Bind a UDP socket on our LAN IP and build an `Rtc` with host + reflexive
/// candidates already added (so the generated SDP carries them — no trickle).
/// With TURN credentials, also allocate a relay on the same socket and add
/// it as a relayed candidate (the lowest priority: a direct path wins).
fn new_rtc<P: Platform>(ctx: &NetCtx<P>) -> Option<(Rtc, RtcIo)> {
    ensure_crypto();
    let my_ip = ctx.identity.lock().ip.clone();
    let socket = UdpSocket::bind(format!("{my_ip}:0"))
        .or_else(|_| UdpSocket::bind("0.0.0.0:0"))
        .ok()?;
    let local = socket.local_addr().ok()?;
    let mut rtc = Rtc::builder().build(Instant::now());
    let only_relay = ctx.config.turn_only;
    if !only_relay {
        if let Ok(host) = Candidate::host(local, "udp") {
            rtc.add_local_candidate(host);
        }
        if let Some(server) = ctx.config.stun_server() {
            if let Some(refl) = stun_binding(&socket, server) {
                if let Ok(c) = Candidate::server_reflexive(refl, local, "udp") {
                    rtc.add_local_candidate(c);
                }
            }
        }
    }
    let mut turn_client = None;
    // Each UDP address in turn (3478, then 443 behind a firewall that only
    // lets that through); a failed allocation leaves the direct candidates
    // as they were.
    for cfg in turn_credentials(ctx)
        .map(|c| c.udp_configs())
        .unwrap_or_default()
    {
        if let Some(client) = turn::allocate(&socket, cfg, Duration::from_secs(4)) {
            if let Some(Ok(c)) = client
                .relayed_addr()
                .map(|r| Candidate::relayed(r, local, "udp"))
            {
                rtc.add_local_candidate(c);
                turn_client = Some(client);
                break;
            }
        }
    }
    Some((
        rtc,
        RtcIo {
            socket,
            turn: turn_client,
        },
    ))
}

/// Initiator: create an offer with a data channel. Returns the rtc/socket to
/// keep, the pending state, and the serialized offer SDP to signal.
pub fn create_offer<P: Platform>(ctx: &NetCtx<P>) -> Option<(Rtc, RtcIo, SdpPendingOffer, String)> {
    let (mut rtc, socket) = new_rtc(ctx)?;
    let mut api = rtc.sdp_api();
    api.add_channel("data".to_string());
    let (offer, pending) = api.apply()?;
    let sdp = serde_json::to_string(&offer).ok()?;
    Some((rtc, socket, pending, sdp))
}

/// Initiator: apply the answer SDP and spawn the driver.
pub fn apply_answer_and_run<P: Platform>(
    ctx: NetCtx<P>,
    mut rtc: Rtc,
    socket: RtcIo,
    pending: SdpPendingOffer,
    answer_sdp: &str,
    node_id: String,
) -> bool {
    let Ok(answer) = serde_json::from_str::<SdpAnswer>(answer_sdp) else {
        return false;
    };
    if rtc.sdp_api().accept_answer(pending, answer).is_err() {
        return false;
    }
    std::thread::spawn(move || drive(ctx, rtc, socket, node_id));
    true
}

/// Responder: accept an offer SDP, spawn the driver, and return the answer SDP.
pub fn accept_offer_and_run<P: Platform>(
    ctx: NetCtx<P>,
    offer_sdp: &str,
    node_id: String,
) -> Option<String> {
    let offer: SdpOffer = serde_json::from_str(offer_sdp).ok()?;
    let (mut rtc, socket) = new_rtc(&ctx)?;
    let answer = rtc.sdp_api().accept_offer(offer).ok()?;
    let sdp = serde_json::to_string(&answer).ok()?;
    std::thread::spawn(move || drive(ctx, rtc, socket, node_id));
    Some(sdp)
}

/// The canonical str0m drive loop for one connection. Pumps `poll_output` to
/// completion before each input (the cardinal str0m rule), ferries app frames
/// over the data channel, and registers/unregisters the peer's live link.
/// How long a WebRTC session may take to open its data channel.
const OPEN_WITHIN: Duration = Duration::from_secs(30);

/// Send what the TURN client has queued to its server.
fn flush_turn(socket: &UdpSocket, turn: &mut Option<TurnClient>) {
    if let Some(t) = turn.as_mut() {
        let server = t.server();
        while let Some(p) = t.poll_transmit() {
            let _ = socket.send_to(&p, server);
        }
    }
}

fn drive<P: Platform>(ctx: NetCtx<P>, mut rtc: Rtc, io: RtcIo, node_id: String) {
    let RtcIo { socket, mut turn } = io;
    let relayed = turn.as_ref().and_then(TurnClient::relayed_addr);
    let local = socket.local_addr().ok();
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<String>();
    let my_conn_id = RTC_CONN_SEQ.fetch_add(1, Ordering::Relaxed);
    let mut cid: Option<ChannelId> = None;
    let mut registered = false;
    let mut lost_race = false;
    let mut buf = vec![0u8; 2000];
    let started = Instant::now();

    loop {
        if !rtc.is_alive() {
            break;
        }
        // A session that never opened stops: after `OPEN_WITHIN`, or once
        // the peer is linked another way (QUIC won the race). Otherwise its
        // ICE checks would keep this thread waking ~150 times a second, for
        // good.
        if !registered && (started.elapsed() > OPEN_WITHIN || super::is_direct(&ctx, &node_id)) {
            rtc.disconnect();
            break;
        }
        // Drain queued outgoing app frames into the data channel (once open).
        if let Some(c) = cid {
            while let Ok(frame) = rx.try_recv() {
                if let Some(mut ch) = rtc.channel(c) {
                    let _ = ch.write(false, frame.as_bytes());
                }
            }
        }

        // Pump all output until str0m asks for a timeout.
        let timeout = loop {
            match rtc.poll_output() {
                Ok(Output::Timeout(t)) => break t,
                Ok(Output::Transmit(t)) => match turn.as_mut() {
                    // From the relayed candidate: through the allocation.
                    Some(tc) if Some(t.source) == relayed => {
                        tc.send_to_peer(Instant::now(), t.destination, &t.contents);
                        flush_turn(&socket, &mut turn);
                    }
                    _ => {
                        let _ = socket.send_to(&t.contents, t.destination);
                    }
                },
                Ok(Output::Event(e)) => match e {
                    Event::ChannelOpen(id, _) => {
                        cid = Some(id);
                        if !registered {
                            // Like the punch path: never clobber a link that
                            // already exists (e.g. WS); if we lost the race,
                            // close this session instead.
                            let mut g = ctx.ws_conns.lock();
                            if let std::collections::hash_map::Entry::Vacant(slot) =
                                g.entry(node_id.clone())
                            {
                                slot.insert((my_conn_id, crate::engine::Route::direct(tx.clone())));
                                drop(g);
                                registered = true;
                                mark_live(&ctx, &node_id, TransportKind::WebRtc, None);
                            } else {
                                lost_race = true;
                            }
                        }
                    }
                    Event::ChannelData(data) => {
                        if let Ok(WsFrame::Msg(env)) = serde_json::from_slice::<WsFrame>(&data.data)
                        {
                            handle_incoming(&ctx, &env, Some(&node_id), String::new(), "WebRTC");
                        }
                    }
                    Event::ChannelClose(_) => rtc.disconnect(),
                    _ => {}
                },
                Err(_) => {
                    release_turn(&socket, &mut turn);
                    cleanup(&ctx, &node_id, my_conn_id, registered);
                    return;
                }
            }
        };

        if lost_race {
            rtc.disconnect();
            break;
        }

        // Stop if a newer link replaced us or the heartbeat evicted us.
        if registered {
            let still = ctx
                .ws_conns
                .lock()
                .get(&node_id)
                .map(|(id, _)| *id == my_conn_id)
                .unwrap_or(false);
            if !still || !ctx.p2p_conns.lock().contains_key(&node_id) {
                break;
            }
        }

        // Read one datagram (bounded so we revisit outgoing/eviction promptly).
        let now = Instant::now();
        let timeout = match turn.as_ref().and_then(TurnClient::poll_timeout) {
            Some(t) => timeout.min(t),
            None => timeout,
        };
        let dur = if timeout <= now {
            Duration::from_millis(1)
        } else {
            (timeout - now).min(Duration::from_millis(250))
        };
        let _ = socket.set_read_timeout(Some(dur));
        buf.resize(2000, 0);
        match socket.recv_from(&mut buf) {
            Ok((n, source)) if turn.as_ref().is_some_and(|t| t.server() == source) => {
                // From the TURN server: its own replies, or a peer's packet
                // relayed to our allocation (which is where it was sent).
                let got = turn
                    .as_mut()
                    .and_then(|t| t.handle_packet(Instant::now(), &buf[..n]));
                flush_turn(&socket, &mut turn);
                if let (Some(r), Some(dest)) = (got, relayed) {
                    if let Ok(contents) = r.data.as_slice().try_into() {
                        let _ = rtc.handle_input(Input::Receive(
                            Instant::now(),
                            Receive {
                                proto: Protocol::Udp,
                                source: r.peer,
                                destination: dest,
                                contents,
                            },
                        ));
                    }
                }
            }
            Ok((n, source)) => {
                let dest = local.unwrap_or(source);
                if let Ok(contents) = (&buf[..n]).try_into() {
                    let _ = rtc.handle_input(Input::Receive(
                        Instant::now(),
                        Receive {
                            proto: Protocol::Udp,
                            source,
                            destination: dest,
                            contents,
                        },
                    ));
                }
            }
            Err(_) => {
                let _ = rtc.handle_input(Input::Timeout(Instant::now()));
            }
        }
        if let Some(t) = turn.as_mut() {
            t.handle_timeout(Instant::now());
            flush_turn(&socket, &mut turn);
        }
    }

    release_turn(&socket, &mut turn);
    cleanup(&ctx, &node_id, my_conn_id, registered);
}

/// Hand the relay allocation back (Refresh with lifetime 0).
fn release_turn(socket: &UdpSocket, turn: &mut Option<TurnClient>) {
    if let Some(t) = turn.as_mut() {
        t.close(Instant::now());
    }
    flush_turn(socket, turn);
}

fn cleanup<P: Platform>(ctx: &NetCtx<P>, node_id: &str, my_conn_id: u64, registered: bool) {
    if !registered {
        return;
    }
    {
        let mut g = ctx.ws_conns.lock();
        if g.get(node_id)
            .map(|(id, _)| *id == my_conn_id)
            .unwrap_or(false)
        {
            g.remove(node_id);
        }
    }
    drop_live(ctx, node_id);
}
