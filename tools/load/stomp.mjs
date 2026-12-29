// The small part of STOMP 1.2 over WebSocket that the chat needs. Uses the WebSocket built into Node 22+.
import { performance } from "node:perf_hooks";

const LOCAL_HOSTS = new Set(["127.0.0.1", "localhost"]);
const HEARTBEAT_MS = 10_000;

/** Accepts only http://127.0.0.1:<port> or http://localhost:<port>; this harness must never reach a shared server. */
export function requireLocalUrl(value) {
  const url = URL.canParse(value) ? new URL(value) : null;
  if (url?.protocol !== "http:" || !LOCAL_HOSTS.has(url.hostname) || url.username || url.search || url.hash || url.pathname !== "/") {
    throw new Error(`Only a loopback http address is allowed as the load target, got: ${value}`);
  }
  return url.origin;
}

const escapes = { "\\": "\\\\", "\r": "\\r", "\n": "\\n", ":": "\\c" };
const unescapes = { "\\\\": "\\", "\\r": "\r", "\\n": "\n", "\\c": ":" };
const escape = (text) => String(text).replace(/[\\\r\n:]/g, (c) => escapes[c]);
const unescape = (text) => text.replace(/\\[\\rnc]/g, (c) => unescapes[c]);
const rawHeaders = new Set(["CONNECT", "CONNECTED"]); // the specification does not escape these two

export function encodeFrame(command, headers = {}, body = "") {
  const clean = rawHeaders.has(command) ? String : escape;
  const lines = Object.entries(headers).map(([name, value]) => `${clean(name)}:${clean(value)}`);
  return `${[command, ...lines].join("\n")}\n\n${body}\0`;
}

export function decodeFrames(text) {
  return text.split("\0").map((part) => part.replace(/^[\r\n]+/, "")).filter(Boolean).map((part) => {
    const split = part.indexOf("\n\n");
    const [command, ...lines] = part.slice(0, split).split(/\r?\n/);
    const clean = rawHeaders.has(command) ? String : unescape;
    const headers = Object.fromEntries(lines.map((line) => {
      const colon = line.indexOf(":");
      return [clean(line.slice(0, colon)), clean(line.slice(colon + 1))];
    }));
    return { command, headers, body: part.slice(split + 2) };
  });
}

/**
 * One signed-in chat connection. `onMessage` gets the parsed chat message. `ended` resolves with the reason, the
 * close code and the time when the connection is gone. With `subscribe: false` it can send but does not listen.
 */
export class ChatConnection {
  #socket;
  #heartbeat;
  #error = null;
  #end;
  open = false;
  ended = new Promise((resolve) => { this.#end = resolve; });

  constructor({ url, token, projectId, subscribe = true, onMessage = () => {} }) {
    Object.assign(this, { url: requireLocalUrl(url), token, projectId, subscribe, onMessage });
  }

  connect(timeoutMs = 30_000) {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => { reject(new Error("STOMP connect timed out")); this.close(); }, timeoutMs);
      this.#socket = new WebSocket(`${this.url.replace("http", "ws")}/ws/chat`);
      this.#socket.onopen = () => this.#socket.send(encodeFrame("CONNECT", {
        "accept-version": "1.2", host: "localhost", Authorization: `Bearer ${this.token}`,
        "heart-beat": `${HEARTBEAT_MS},${HEARTBEAT_MS}`,
      }));
      this.#socket.onmessage = ({ data }) => {
        for (const frame of decodeFrames(String(data))) {
          if (frame.command === "MESSAGE") {
            this.onMessage(JSON.parse(frame.body));
          } else if (frame.command === "CONNECTED") {
            clearTimeout(timer);
            this.open = true;
            this.#heartbeat = setInterval(() => this.#socket.send("\n"), HEARTBEAT_MS);
            if (this.subscribe) {
              this.#socket.send(encodeFrame("SUBSCRIBE", { id: "chat", destination: `/topic/projects/${this.projectId}/chat` }));
            }
            resolve(this);
          } else if (frame.command === "ERROR") {
            this.#error = frame.headers.message ?? "ERROR frame";
          }
        }
      };
      this.#socket.onclose = ({ code, reason }) => {
        clearTimeout(timer);
        clearInterval(this.#heartbeat);
        this.open = false;
        const cause = this.#error ?? (reason || `closed with code ${code}`);
        this.#end({ cause, code, at: performance.now() });
        reject(new Error(cause)); // no effect once connected
      };
    });
  }

  send(content) {
    this.#socket.send(encodeFrame("SEND",
      { destination: `/app/projects/${this.projectId}/chat.sendMessage`, "content-type": "application/json" },
      JSON.stringify({ content, messageType: "TEXT", fileId: null })));
  }

  close() {
    this.#socket?.close();
  }
}
