/** Screen snapshots, a phone's screen video and camera pictures arrive as
 *  raw bytes on one Tauri channel (`src-tauri/src/media_stream.rs` has the
 *  layout): no JSON, no base64. The channel is open while anything listens. */
import { Channel } from "@tauri-apps/api/core";
import { commands } from "../bindings";

/** 1: screen snapshot (JPEG), 2: video delta, 3: video key frame (H.264,
 *  Annex B), 4: camera snapshot (JPEG). */
export type MediaKind = 1 | 2 | 3 | 4;

export interface MediaFrame {
  kind: MediaKind;
  /** The sender's node id. */
  from: string;
  /** The low 32 bits of the sender's frame count. */
  seq: number;
  /** Video only (0 for pictures). */
  width: number;
  height: number;
  /** When the sender sent it, ms since the epoch by its clock (0: not said). */
  sentAt: number;
  /** The picture or frame: a view of the received message, not a copy. */
  data: Uint8Array;
}

type Handler = (f: MediaFrame) => void;

const handlers = new Set<Handler>();
const decoder = new TextDecoder();
let opened = false;

function parse(msg: ArrayBuffer | ArrayLike<number>): MediaFrame | null {
  const buf = msg instanceof ArrayBuffer ? msg : new Uint8Array(msg as ArrayLike<number>).buffer;
  if (buf.byteLength < 18) return null;
  const v = new DataView(buf);
  const fromLen = v.getUint8(1);
  const at = 18 + fromLen;
  if (buf.byteLength < at) return null;
  return {
    kind: v.getUint8(0) as MediaKind,
    from: decoder.decode(new Uint8Array(buf, 18, fromLen)),
    seq: v.getUint32(2, true),
    width: v.getUint16(6, true),
    height: v.getUint16(8, true),
    sentAt: Number(v.getBigUint64(10, true)),
    data: new Uint8Array(buf, at),
  };
}

/** Receive every frame until the returned function is called. */
export function subscribeMedia(h: Handler): () => void {
  handlers.add(h);
  if (!opened) {
    opened = true;
    const ch = new Channel<ArrayBuffer>();
    ch.onmessage = (msg) => {
      const f = parse(msg);
      if (f) for (const fn of handlers) fn(f);
    };
    // The generated binding types the channel as its Rust payload.
    commands.mediaStreamOpen(ch as unknown as Parameters<typeof commands.mediaStreamOpen>[0]).catch(() => {
      opened = false;
    });
  }
  return () => {
    handlers.delete(h);
    if (handlers.size === 0 && opened) {
      opened = false;
      commands.mediaStreamClose().catch(() => {});
    }
  };
}
