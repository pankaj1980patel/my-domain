//! Engine configuration, fixed at start.
//!
//! Before this existed, values like the STUN server were constants buried in
//! the transport files, so tests had to reach Google's STUN server over the
//! internet and couldn't skip connect-ladder rungs. Pass a `CoreConfig` to
//! `Engine::start_with_config`; `Engine::start` uses `CoreConfig::default()`.
//!
//! Node analogy: the options object you pass to a library's constructor.

/// Which connect-ladder rungs `Engine::connect` may try (see
/// `learnings/01-architecture.md`). All enabled by default. Disabling rungs
/// lets tests exercise a specific path, and lets a user force one when
/// debugging ("only try hole punching").
#[derive(Clone, Debug)]
pub struct ConnectRungs {
    /// 0. Direct QUIC to the peer's advertised address (reliable, encrypted,
    ///    multiplexed; preferred whenever it works).
    pub quic: bool,
    /// 1. Exchange QUIC addresses through a signal; both sides dial.
    pub signaled_quic: bool,
    /// 3. STUN + UDP hole punch.
    pub punch: bool,
    /// 4. WebRTC data channel (needs the `webrtc` cargo feature).
    pub webrtc: bool,
    /// 2. Relay through the registry server's WebSocket `/relay` (brought up
    ///    before 3 and 4, which then try to upgrade it).
    pub relay: bool,
}

impl Default for ConnectRungs {
    fn default() -> Self {
        ConnectRungs {
            quic: true,
            signaled_quic: true,
            punch: true,
            webrtc: true,
            relay: true,
        }
    }
}

impl ConnectRungs {
    /// Every rung off; switch on the ones you want (usable in `const`s).
    pub const NONE: Self = ConnectRungs {
        quic: false,
        signaled_quic: false,
        punch: false,
        webrtc: false,
        relay: false,
    };

    /// Every rung off; switch on the ones you want.
    pub fn none() -> Self {
        Self::NONE
    }
}

/// How often idle links are pinged, and how long silence means "dead".
///
/// The interval must stay under the NAT mapping timeout of typical routers
/// (often 30 s): a mapping that expires closes a punched path. Every ping
/// also wakes a phone's radio, so it shouldn't be any shorter than needed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct KeepAlive {
    /// `None`: never ping (links then die after `idle_timeout` of silence).
    pub interval: Option<std::time::Duration>,
    pub idle_timeout: std::time::Duration,
}

impl Default for KeepAlive {
    fn default() -> Self {
        KeepAlive {
            interval: Some(std::time::Duration::from_secs(20)),
            idle_timeout: std::time::Duration::from_secs(60),
        }
    }
}

/// Mobile networks (carrier NATs) forget an idle UDP mapping sooner than a
/// home router: ping at least this often there ...
pub const MOBILE_KEEPALIVE: std::time::Duration = std::time::Duration::from_secs(15);
/// ... and call a link dead after this much silence.
pub const MOBILE_IDLE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(45);

impl KeepAlive {
    /// The keep-alive for links made on `net`: on mobile data, at most
    /// `MOBILE_KEEPALIVE` / `MOBILE_IDLE_TIMEOUT` (never longer than
    /// configured, and never pinging when configured not to); elsewhere as
    /// configured (a home router keeps a UDP mapping 30 s or more).
    pub fn for_network(self, net: NetKind) -> KeepAlive {
        match net {
            NetKind::Mobile => KeepAlive {
                interval: self.interval.map(|i| i.min(MOBILE_KEEPALIVE)),
                idle_timeout: self.idle_timeout.min(MOBILE_IDLE_TIMEOUT),
            },
            _ => self,
        }
    }
}

/// The kind of network this device is on, as the platform says
/// (`Engine::network_changed_on`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(feature = "specta", derive(specta::Type))]
#[serde(rename_all = "snake_case")]
pub enum NetKind {
    /// Not said (the desktop's IP watcher).
    #[default]
    Unknown,
    Wifi,
    Ethernet,
    Mobile,
    /// No network at all.
    Offline,
}

impl NetKind {
    /// `"wifi"`, `"ethernet"`, `"mobile"` (or `"cellular"`), `"offline"`
    /// (or `"none"`); anything else is `Unknown`.
    pub fn parse(s: &str) -> NetKind {
        match s.trim().to_ascii_lowercase().as_str() {
            "wifi" => NetKind::Wifi,
            "ethernet" => NetKind::Ethernet,
            "mobile" | "cellular" => NetKind::Mobile,
            "offline" | "none" => NetKind::Offline,
            _ => NetKind::Unknown,
        }
    }
}

#[derive(Clone, Debug)]
pub struct CoreConfig {
    /// STUN servers (`host:port`) used to learn our public address for hole
    /// punching and WebRTC. Empty = no STUN (LAN/host candidates only), which
    /// is what loopback tests want.
    pub stun_servers: Vec<String>,
    /// Let the WebRTC rung use a TURN relay (Cloudflare's, through the
    /// server's `GET /turn/credentials`) when the server has one set up.
    /// Direct candidates stay preferred; the relay is the last resort. A
    /// server without TURN, or any error fetching credentials, means none.
    pub turn: bool,
    /// Fixed relay credentials instead of asking the server (tests; also a
    /// way to point a build at its own TURN service).
    pub turn_credentials: Option<crate::nat::turn::TurnCredentials>,
    /// Offer only the relayed candidate (no host or reflexive ones), so the
    /// WebRTC link can only come up through the relay. Tests use it to prove
    /// the relay path; it is also a privacy setting (hides addresses from
    /// the peer).
    pub turn_only: bool,
    pub rungs: ConnectRungs,
    /// When sending to a peer with no live link, first open a QUIC link to it
    /// (if it advertises a QUIC port) and send over that, instead of a lone
    /// UDP datagram / TCP connection. The link is then reused.
    pub auto_quic: bool,
    /// Relay WebSocket URL. `None` = derive from the server URL
    /// (`http://host:port` -> `ws://host:port/relay`). Tests point this at a
    /// fake relay.
    pub relay_url: Option<String>,
    /// Ask the home router to forward our QUIC port (UPnP, else PCP /
    /// NAT-PMP). `None` = don't
    /// (tests, or networks where it's unwanted).
    pub port_mapper: Option<std::sync::Arc<dyn crate::nat::portmap::PortMapper>>,
    /// Automatic LAN discovery: advertise and browse via mDNS / DNS-SD, and
    /// send a beacon when signing in. (`Engine::scan_lan` works either way.)
    pub mdns: bool,
    /// Also run mDNS on the loopback interface (tests on one machine).
    pub mdns_loopback: bool,
    /// Link keep-alive (QUIC and the connectionless-link heartbeat).
    pub keepalive: KeepAlive,
    /// While logged in, keep a WebSocket to the server open, so signals
    /// arrive over it instantly. OFF by default: it would make every device
    /// depend on the server just to be reachable, and the server should only
    /// introduce devices. Without it, the server still uses a device's
    /// WebSocket for a signal when one happens to be open (e.g. a relay
    /// session), and FCM otherwise.
    pub signal_channel: bool,
    /// While the app is in the background (`Engine::set_background`), close
    /// links that carried no messages for this long, so keep-alive pings
    /// stop waking the radio. A send re-opens a link on demand, and a push
    /// reaches a device with none. `None`: never close idle links.
    pub idle_close_after: Option<std::time::Duration>,
    /// Send screen and audio frames as binary records over QUIC (and the
    /// relay, when its server forwards binary frames) to peers that read
    /// them (`transport::media`), and say this end reads them.
    /// On by default; off behaves like an app from before (tests use it to
    /// play an older peer).
    pub bin_media: bool,
    /// Synced folders (`features::folder_sync`): this end says `sync` in
    /// its status and understands the `sync_*` messages. On by default;
    /// off behaves like an app from before (tests use it to play an older
    /// peer).
    pub folder_sync: bool,
    /// Device nicknames, icons and colours shared between your devices
    /// (`features::labels`): this end says `labels` in its status and
    /// understands the `labels` message. On by default; off behaves like
    /// an app from before (tests use it to play an older peer).
    pub shared_labels: bool,
    /// The notepad shared between your devices (`features::notes`): this
    /// end says `notes` in its status and understands the `notes` and
    /// `notes_digest` messages. On by default; off behaves like an app
    /// from before (tests use it to play an older peer).
    pub notes: bool,
    /// Reminders on notes (`features::notes`, `notes: 2`): this end says
    /// `notes: 2` and keeps and sends them. On by default; off behaves
    /// like an app from before reminders, `notes: 1` (tests use it to play
    /// an older peer).
    pub note_reminders: bool,
    /// The "Read later" list shared between your devices
    /// (`features::read_later`): this end says `read_later` in its status
    /// and `addr_update` and understands the `read_later` and
    /// `read_later_digest` messages. On by default; off behaves like an app
    /// from before (tests use it to play an older peer).
    pub read_later: bool,
    /// "Check connection" (`features::diag`): this end says `ping` in its
    /// status and answers pings and speed tests. On by default; off
    /// behaves like an app from before (tests use it to play an older
    /// peer).
    pub diag: bool,
    /// Sending Wake-on-LAN packets for your other devices
    /// (`features::wake`): this end says `wol` in its status and
    /// `addr_update` and understands `wake_relay`. On by default; off
    /// behaves like an app from before (tests use it to play an older
    /// peer).
    pub wake_relay: bool,
    /// A phone's camera on a computer (`features::camera`): this end says
    /// `camera_view` in its status and `addr_update` and understands the
    /// camera messages. On by default; off behaves like an app from
    /// before (tests use it to play an older peer).
    pub camera: bool,
    /// Countdown timers shared between your devices (`features::timers`):
    /// this end says `timers` in its status and `addr_update` and
    /// understands the `timers` message. On by default; off behaves like
    /// an app from before (tests use it to play an older peer).
    pub timers: bool,
    /// "How your devices are connected" (`features::links_map`): this end
    /// says `links_map` in its status and `addr_update`, sends its own
    /// link list to the devices that say it too, and understands theirs.
    /// On by default; off behaves like an app from before (tests use it
    /// to play an older peer).
    pub links_map: bool,
    /// Nearby media mode (`features::nearby`): this end says `nearby` in
    /// its status and `addr_update`, answers the clock pings, and moves a
    /// running stream to a local link when the other device is near. On
    /// by default; off behaves like an app from before (tests use it to
    /// play an older peer).
    pub nearby: bool,
    /// Smaller, sturdier audio (`features::audio_codec`): this end says
    /// `audio_codec` in its status and `addr_update`, reads ADPCM and
    /// redundant audio records, and sends them to devices that say it too
    /// when the link isn't local. On by default; off behaves like an app
    /// from before.
    pub audio_codec: bool,
    /// Wi-Fi Direct for big transfers (`features::wifi_direct`): this end
    /// says `wifi_direct` in its status and `addr_update` (when the
    /// platform can and the user's switch is on) and understands the
    /// `wifi_direct_*` messages. On by default; off behaves like an app
    /// from before (tests use it to play an older peer).
    pub wifi_direct: bool,
    /// "Share mouse and keyboard" between computers (`features::kvm`):
    /// this end says `kvm` in its status and `addr_update` (only where the
    /// platform can: `Platform::shares_input`, the desktop) and
    /// understands the `kvm_*` messages. On by default; off behaves like
    /// an app from before (tests use it to play an older peer).
    pub kvm: bool,
    /// Insert from phone (`features::insert_capture`): this end says
    /// `insert_capture` in its status and `addr_update` and understands
    /// the `insert_*` messages (a computer asks a phone for a photo or a
    /// scan). On by default; off behaves like an app from before (tests
    /// use it to play an older peer).
    pub insert_capture: bool,
    /// How long such a request waits for the phone
    /// (`features::insert_capture::TIMEOUT`, 3 minutes; tests shorten it).
    pub insert_timeout: std::time::Duration,
    /// Print from the phone on a computer's printer (`features::print`):
    /// this end understands the `print_*` messages and print jobs, and a
    /// computer says `print` in its status and `addr_update` while it
    /// offers printing (`Engine::set_print_offered`). On by default; off
    /// behaves like an app from before (tests use it to play an older
    /// peer).
    pub print: bool,
    /// "Download on <device>" (`features::remote_download`): this end says
    /// `remote_download` in its status and `addr_update`, downloads links
    /// the others ask for and understands the `dl_*` messages. On by
    /// default; off behaves like an app from before (tests use it to play
    /// an older peer).
    pub remote_download: bool,
    /// Rich phone notifications (`features::notif_rich`): this end says
    /// `notif_rich` in its status and `addr_update`, sends and reads the
    /// extra fields (conversation, pictures, private mode) and the app
    /// icon messages. On by default; off behaves like an app from before
    /// (tests use it to play an older peer).
    pub notif_rich: bool,
    /// Batches, pausing and checked retries for file transfers
    /// (`features::batches`): this end says `xfer` in its status and
    /// `addr_update`, groups a folder's or several files' transfers into
    /// one, understands `file_pause` and `batch_end`, and asks again for a
    /// file that arrived damaged. On by default; off behaves like an app
    /// from before (tests use it to play an older peer).
    pub transfer_batches: bool,
    /// Phone media controls (`features::media`): this end says `media_ctl`
    /// in its status and `addr_update`, takes `media_cmd` (play, pause,
    /// next, seek, volume, switch session) and `media_watch`, and sends the
    /// fuller now-playing (times, artwork, what it can skip). On by
    /// default; off behaves like an app from before (tests use it to play
    /// an older peer).
    pub media_ctl: bool,
    /// Verification codes on the computer (`features::otp_relay`): this end
    /// says `otp_relay` in its status and `addr_update`, shows the codes
    /// your phone sends (`otp_code`), and may send them to computers that
    /// say it. On by default; off behaves like an app from before (tests
    /// use it to play an older peer).
    pub otp_relay: bool,
    /// Envelope version 2 (`transport::envelope`): this end says `env: 2`
    /// in its status and `addr_update`, seals version 2 (sender, recipient,
    /// id and time bound to the encryption) for devices that said it, and
    /// refuses copies, stale, misaddressed or misattributed envelopes, and
    /// version 1 from a device seen sending version 2. On by default; off
    /// behaves like an app from before (tests use it to play an older peer).
    pub envelope_v2: bool,
    /// Signed envelopes (`transport::envelope`, `env: 3`): this end signs
    /// version 2 envelopes with its device key for devices that said
    /// `env: 3`, checks the signatures it gets against the key pinned for
    /// the sender, and refuses unsigned ones from a device seen signing.
    /// On by default; off plays an app from before signatures (`env: 2`).
    pub envelope_sig: bool,
    /// The smallest transfer (bytes still to send) that tries Wi-Fi Direct.
    pub wifi_direct_min: u64,
    /// How long setting Wi-Fi Direct up may take before the transfer just
    /// stays on its link.
    pub wifi_direct_setup: std::time::Duration,
    /// Try Wi-Fi Direct over a link on the local network too (tests:
    /// their links are all local). Off: only over the relay, a punched
    /// path, WebRTC, Bluetooth or a direct link over the internet.
    pub wifi_direct_on_lan: bool,
    /// Opus audio (`features::opus_audio`): this end says `audio_codec: 2`
    /// (with `audio_codec` on), reads Opus records, sends them to devices
    /// that say 2, and carries audio over a Bluetooth link to such a
    /// device. On by default; off behaves like the ADPCM-only app before.
    pub audio_opus: bool,
    /// How often a synced folder is scanned and compared with the other
    /// device while there's a link to it.
    pub sync_every: std::time::Duration,
    /// Treat every synced folder's disk as one where names that differ
    /// only by letter case are the same file, without asking the disk
    /// (tests: a Linux temp folder tells them apart, a Mac's doesn't).
    /// Off: each folder's disk is asked once.
    pub sync_fold_case: bool,
    /// Treat every synced folder's disk as one where two spellings of the
    /// same name in Unicode ("é" as one character, or as "e" and an
    /// accent) are the same file, without asking the disk (tests: a Mac's
    /// disk does that, a Linux or Windows one doesn't). Off: each
    /// folder's disk is asked once.
    pub sync_fold_norm: bool,
    /// How long a passphrase change (`features::rekey`) waits for devices
    /// that are offline before it ends without them (they then need the
    /// new passphrase typed in). Tests make it short.
    pub key_rotation_ttl: std::time::Duration,
}

impl Default for CoreConfig {
    fn default() -> Self {
        CoreConfig {
            // Two independent providers: NAT classification needs answers
            // from two different destinations.
            stun_servers: vec![
                "stun.l.google.com:19302".into(),
                "stun.cloudflare.com:3478".into(),
            ],
            turn: true,
            turn_credentials: None,
            turn_only: false,
            rungs: ConnectRungs::default(),
            auto_quic: true,
            relay_url: None,
            port_mapper: Some(std::sync::Arc::new(crate::nat::portmap::FirstOf::standard())),
            mdns: true,
            mdns_loopback: false,
            keepalive: KeepAlive::default(),
            signal_channel: false,
            idle_close_after: Some(std::time::Duration::from_secs(180)),
            bin_media: true,
            folder_sync: true,
            shared_labels: true,
            notes: true,
            note_reminders: true,
            read_later: true,
            diag: true,
            wake_relay: true,
            camera: true,
            timers: true,
            links_map: true,
            nearby: true,
            audio_codec: true,
            wifi_direct: true,
            kvm: true,
            insert_capture: true,
            insert_timeout: crate::features::insert_capture::TIMEOUT,
            print: true,
            remote_download: true,
            notif_rich: true,
            transfer_batches: true,
            media_ctl: true,
            otp_relay: true,
            envelope_v2: true,
            envelope_sig: true,
            wifi_direct_min: crate::features::wifi_direct::MIN_SIZE,
            wifi_direct_setup: crate::features::wifi_direct::SETUP_TIMEOUT,
            wifi_direct_on_lan: false,
            audio_opus: true,
            sync_every: std::time::Duration::from_secs(30),
            sync_fold_case: false,
            sync_fold_norm: false,
            key_rotation_ttl: crate::features::rekey::TTL,
        }
    }
}

impl CoreConfig {
    /// The first configured STUN server that resolves to an IPv4 address.
    pub fn stun_server(&self) -> Option<std::net::SocketAddr> {
        self.stun_addrs().into_iter().next()
    }

    /// Every configured STUN server, resolved: one IPv4 address per entry,
    /// duplicates dropped (NAT classification needs distinct destinations).
    pub fn stun_addrs(&self) -> Vec<std::net::SocketAddr> {
        use std::net::ToSocketAddrs;
        let mut out = Vec::new();
        for s in &self.stun_servers {
            let first_v4 = s
                .to_socket_addrs()
                .ok()
                .and_then(|mut it| it.find(|a| a.is_ipv4()));
            if let Some(a) = first_v4 {
                if !out.contains(&a) {
                    out.push(a);
                }
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn mobile_data_pings_sooner_and_nothing_else_changes() {
        let base = KeepAlive::default();
        let m = base.for_network(NetKind::Mobile);
        assert_eq!(m.interval, Some(MOBILE_KEEPALIVE));
        assert_eq!(m.idle_timeout, MOBILE_IDLE_TIMEOUT);
        for net in [
            NetKind::Wifi,
            NetKind::Ethernet,
            NetKind::Unknown,
            NetKind::Offline,
        ] {
            assert_eq!(base.for_network(net), base);
        }
        // Never longer than configured (tests use short ones), never
        // pinging when told not to.
        let short = KeepAlive {
            interval: Some(Duration::from_secs(1)),
            idle_timeout: Duration::from_secs(3),
        };
        assert_eq!(short.for_network(NetKind::Mobile), short);
        let silent = KeepAlive {
            interval: None,
            idle_timeout: Duration::from_secs(60),
        };
        assert_eq!(silent.for_network(NetKind::Mobile).interval, None);
    }

    #[test]
    fn network_kinds_parse() {
        assert_eq!(NetKind::parse("wifi"), NetKind::Wifi);
        assert_eq!(NetKind::parse(" Cellular "), NetKind::Mobile);
        assert_eq!(NetKind::parse("mobile"), NetKind::Mobile);
        assert_eq!(NetKind::parse("ethernet"), NetKind::Ethernet);
        assert_eq!(NetKind::parse("none"), NetKind::Offline);
        assert_eq!(NetKind::parse("vpn"), NetKind::Unknown);
    }
}
