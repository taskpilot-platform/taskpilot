import assert from "node:assert/strict";
import test from "node:test";
import { decodeFrames, encodeFrame, requireLocalUrl } from "./stomp.mjs";

test("frames survive a round trip, including escaped headers and UTF-8 bodies", () => {
  const [frame] = decodeFrames(encodeFrame("SEND", { destination: "/app/a:b\nc\\d" }, "xin chào"));
  assert.deepEqual(frame, { command: "SEND", headers: { destination: "/app/a:b\nc\\d" }, body: "xin chào" });
});

test("heartbeats are skipped and several frames in one message are all read", () => {
  assert.deepEqual(decodeFrames("\n"), []);
  const two = decodeFrames(encodeFrame("MESSAGE", { a: "1" }, "x") + "\n" + encodeFrame("ERROR", { message: "no" }));
  assert.deepEqual(two.map((f) => [f.command, f.body]), [["MESSAGE", "x"], ["ERROR", ""]]);
});

test("the token is sent as is because CONNECT headers are not escaped", () => {
  assert.match(encodeFrame("CONNECT", { Authorization: "Bearer a:b" }), /Authorization:Bearer a:b\n/);
});

test("only a plain loopback address may be used as a target", () => {
  assert.equal(requireLocalUrl("http://127.0.0.1:18094"), "http://127.0.0.1:18094");
  assert.equal(requireLocalUrl("http://localhost:18094/"), "http://localhost:18094");
  for (const bad of ["https://taskpilot.example.com", "http://127.0.0.1.example.com", "http://user@127.0.0.1:1",
    "http://127.0.0.1:1/x?y", "http://0.0.0.0:1", "ftp://127.0.0.1", "nonsense", undefined]) {
    assert.throws(() => requireLocalUrl(bad), /loopback/, String(bad));
  }
});
