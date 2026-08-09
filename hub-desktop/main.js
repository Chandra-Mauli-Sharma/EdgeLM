// EdgeLM Hub — Electron main process.
//
// The Hub's control surface is the OpenAI-compatible HTTP shim inside the runtime-service
// process on the phone (127.0.0.1:1408, DEBUG builds). A computer reaches it over adb:
//   adb forward tcp:1408 tcp:1408   → localhost:1408 on this machine hits the device shim.
//
// All HTTP happens HERE, in the main process (Node's http), not in the renderer — so there
// is no CORS/mixed-content friction, and the renderer only ever talks to us over IPC.

const { app, BrowserWindow, ipcMain, shell } = require("electron");
const http = require("http");
const fs = require("fs");
const { spawn, execFile } = require("child_process");
const path = require("path");

let win;
// Where the device shim is reached. Host/port are adjustable from the UI (Settings).
let target = { host: "127.0.0.1", port: 1408 };

// ---- Persisted preferences ------------------------------------------------------
// Window geometry and the adb target lived only in memory, so every launch reset to a
// default-sized window pointed at 127.0.0.1:1408. One small JSON file in userData fixes
// both. Deliberately not electron-store: this is two keys, not worth a dependency.
const PREFS_FILE = () => path.join(app.getPath("userData"), "hub-prefs.json");
let prefs = { bounds: null, target: null };

function loadPrefs() {
  try { prefs = { ...prefs, ...JSON.parse(fs.readFileSync(PREFS_FILE(), "utf8")) }; } catch (_) {}
  if (prefs.target && prefs.target.host) target = { ...target, ...prefs.target };
}
// Debounced: 'resize' fires continuously while dragging, and we don't want a disk write per frame.
let saveTimer = null;
function savePrefs() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => {
    try {
      if (win && !win.isDestroyed() && !win.isMinimized()) prefs.bounds = win.getBounds();
      prefs.target = target;
      fs.writeFileSync(PREFS_FILE(), JSON.stringify(prefs, null, 2));
    } catch (_) { /* a read-only profile shouldn't crash the app */ }
  }, 400);
}

// The app's own topbar IS the title bar (it already sets -webkit-app-region: drag), so the
// overlay height must match it or the drag region and the buttons disagree.
const TITLEBAR_HEIGHT = 56;
// Window-control colours per theme. `titleBarOverlay` keeps the NATIVE minimise/maximise/close
// — correct snap, tooltips and accessibility — but paints them in brand colours, instead of a
// stock light-grey Windows bar bolted onto a near-black app.
const OVERLAY = {
  dark: { color: "#0B0E10", symbolColor: "#B4C0C5", height: TITLEBAR_HEIGHT },
  light: { color: "#f3f6f4", symbolColor: "#46524f", height: TITLEBAR_HEIGHT },
};

function createWindow() {
  const b = prefs.bounds || {};
  win = new BrowserWindow({
    // Restore where the user left it. Only x/y if we actually stored them, so a first run
    // still centres, and a monitor that's since been unplugged doesn't strand the window.
    width: b.width || 1180,
    height: b.height || 820,
    ...(Number.isInteger(b.x) && Number.isInteger(b.y) ? { x: b.x, y: b.y } : {}),
    minWidth: 900,
    minHeight: 600,
    backgroundColor: "#0B0E10",
    title: "EdgeLM Hub",
    // Window/taskbar icon. On Windows the packaged .exe takes its icon from the .ico
    // electron-builder generates, but this is what `npm start` and Linux use — without it
    // you get the generic Electron atom, which is how an app looks unfinished.
    icon: path.join(__dirname, "assets", "icon.png"),
    // Hidden native bar + overlaid native controls. On macOS this yields traffic lights over
    // our own topbar, positioned to sit level with the wordmark.
    titleBarStyle: "hidden",
    titleBarOverlay: OVERLAY.dark,
    trafficLightPosition: { x: 16, y: 20 },
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  win.removeMenu();
  win.on("resize", savePrefs);
  win.on("move", savePrefs);
  win.on("close", savePrefs);
  win.loadFile(path.join(__dirname, "renderer", "index.html"));
  // Open external links (docs) in the system browser, never in-app.
  win.webContents.setWindowOpenHandler(({ url }) => {
    shell.openExternal(url);
    return { action: "deny" };
  });
}

// Repaint the native window controls when the renderer switches theme. Guarded because
// setTitleBarOverlay only exists on Windows/Linux — on macOS the traffic lights are drawn
// by the OS and follow the system appearance, so there's nothing to set.
ipcMain.handle("hub:setTitleBarTheme", (_e, theme) => {
  const o = OVERLAY[theme === "light" ? "light" : "dark"];
  if (win && typeof win.setTitleBarOverlay === "function") {
    try { win.setTitleBarOverlay(o); } catch (_) { /* unsupported platform */ }
  }
  if (win) win.setBackgroundColor(o.color);
  return true;
});

// loadPrefs must run after 'ready' — app.getPath("userData") isn't valid before it.
app.whenReady().then(() => { loadPrefs(); createWindow(); });
app.on("window-all-closed", () => { if (process.platform !== "darwin") app.quit(); });
app.on("activate", () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });

/**
 * Turn a raw socket error into something a person can act on.
 *
 * Node reports these as "write EPIPE" / "read ECONNRESET", which tells you nothing about
 * what to do — and because the Playground surfaces errors directly into the chat bubble,
 * that string was being shown as if the model had said it. All three of these mean the same
 * thing in this setup: the device end of the adb-forwarded socket went away mid-request.
 */
function friendlyNetError(e) {
  const where = `${target.host}:${target.port}`;
  switch (e.code) {
    case "ECONNREFUSED":
      return `No runtime at ${where} — is the app running, and is 'adb forward tcp:${target.port} tcp:${target.port}' set up?`;
    case "EPIPE":
    case "ECONNRESET":
      return `Lost the connection to the device mid-request. The runtime may have been ` +
             `restarted or killed by Android (large models make that likely), or adb forward ` +
             `dropped. Press adb forward, then Reconnect.`;
    case "ETIMEDOUT":
    case "EHOSTUNREACH":
      return `The device stopped responding at ${where}. Check the cable and press Reconnect.`;
    default:
      return e.message;
  }
}

// ---- Core HTTP request to the Hub shim -----------------------------------------
// Resolves to { ok, status, json?, text, error? }. Never throws to the renderer.
function hubRequest({ method = "GET", path: reqPath, body }) {
  return new Promise((resolve) => {
    const payload = body != null ? Buffer.from(typeof body === "string" ? body : JSON.stringify(body)) : null;
    const req = http.request(
      {
        host: target.host,
        port: target.port,
        path: reqPath,
        method,
        headers: payload
          ? { "Content-Type": "application/json", "Content-Length": payload.length }
          : {},
        timeout: 120000,
      },
      (res) => {
        let data = "";
        res.setEncoding("utf8");
        res.on("data", (c) => (data += c));
        res.on("end", () => {
          let json = null;
          try { json = JSON.parse(data); } catch (_) {}
          resolve({ ok: res.statusCode >= 200 && res.statusCode < 300, status: res.statusCode, json, text: data });
        });
      }
    );
    req.on("timeout", () => { req.destroy(); resolve({ ok: false, status: 0, error: "request timed out" }); });
    req.on("error", (e) => resolve({ ok: false, status: 0, error: friendlyNetError(e) }));
    if (payload) req.write(payload);
    req.end();
  });
}

ipcMain.handle("hub:request", (_e, args) => hubRequest(args));

ipcMain.handle("hub:setTarget", (_e, t) => {
  if (t && t.host) target.host = String(t.host);
  if (t && t.port) target.port = parseInt(t.port, 10) || target.port;
  savePrefs();               // so the next launch points at the same device
  return target;
});
ipcMain.handle("hub:getTarget", () => target);

// ---- Streaming chat (SSE) → forwarded to the renderer as IPC events -------------
ipcMain.handle("hub:stream", (e, { path: reqPath, body, streamId }) => {
  return new Promise((resolve) => {
    const payload = Buffer.from(JSON.stringify(body || {}));
    const req = http.request(
      {
        host: target.host, port: target.port, path: reqPath, method: "POST",
        headers: { "Content-Type": "application/json", "Content-Length": payload.length },
        timeout: 120000,
      },
      (res) => {
        res.setEncoding("utf8");
        let buf = "";
        res.on("data", (chunk) => {
          buf += chunk;
          let idx;
          while ((idx = buf.indexOf("\n\n")) >= 0) {
            const frame = buf.slice(0, idx).trim();
            buf = buf.slice(idx + 2);
            if (!frame.startsWith("data:")) continue;
            const payloadStr = frame.slice(5).trim();
            if (payloadStr === "[DONE]") { e.sender.send("hub:stream:end", { streamId }); continue; }
            try {
              const obj = JSON.parse(payloadStr);
              const tok = obj.choices?.[0]?.delta?.content;
              if (tok) e.sender.send("hub:stream:token", { streamId, token: tok });
            } catch (_) {}
          }
        });
        res.on("end", () => { e.sender.send("hub:stream:end", { streamId }); resolve({ ok: true }); });
      }
    );
    req.on("timeout", () => { req.destroy(); e.sender.send("hub:stream:error", { streamId, error: "timed out" }); resolve({ ok: false }); });
    req.on("error", (err) => { e.sender.send("hub:stream:error", { streamId, error: friendlyNetError(err) }); resolve({ ok: false }); });
    req.write(payload);
    req.end();
  });
});

// ---- adb helpers ----------------------------------------------------------------
function runAdb(args) {
  return new Promise((resolve) => {
    execFile("adb", args, { timeout: 15000 }, (err, stdout, stderr) => {
      if (err) resolve({ ok: false, error: (stderr || err.message || "").trim() });
      else resolve({ ok: true, out: (stdout || "").trim() });
    });
  });
}
ipcMain.handle("adb:devices", () => runAdb(["devices"]));
ipcMain.handle("adb:forward", () => runAdb(["forward", `tcp:${target.port}`, `tcp:${target.port}`]));

// ---- Live logcat ----------------------------------------------------------------
// When a model won't load or mtmd misbehaves, the answer is in logcat — and until now that
// meant leaving the Hub for a terminal. We stream it in instead.
//
// Filtered by tag rather than dumping everything: an unfiltered logcat on a busy phone is
// thousands of lines a second, which would drown the renderer in IPC traffic and tell you
// nothing. `-s` restricts to our tags; `-v threadtime` gives timestamp + level + tag.
const LOG_TAGS = [
  "EdgeLMService", "edgelm-vision", "EdgeLMAudioStream", "DownloadWorker",
  "CapabilityBroker", "EdgeLMHttpServer", "AndroidRuntime", "libc",
];
let logProc = null;

function stopLogcat() {
  if (logProc) { try { logProc.kill(); } catch (_) {} logProc = null; }
}

ipcMain.handle("adb:logStart", (e, { clear } = {}) => {
  stopLogcat();
  return new Promise((resolve) => {
    const begin = () => {
      try {
        logProc = spawn("adb", ["logcat", "-v", "threadtime", "-T", "200", "-s", ...LOG_TAGS]);
      } catch (err) {
        resolve({ ok: false, error: err.message }); return;
      }
      let buf = "";
      logProc.stdout.setEncoding("utf8");
      logProc.stdout.on("data", (chunk) => {
        buf += chunk;
        const lines = buf.split("\n");
        buf = lines.pop();                       // keep the partial line for the next chunk
        if (lines.length && e.sender && !e.sender.isDestroyed()) {
          e.sender.send("adb:log", { lines });
        }
      });
      logProc.stderr.setEncoding("utf8");
      logProc.stderr.on("data", (d) => {
        if (e.sender && !e.sender.isDestroyed()) e.sender.send("adb:log", { lines: [`! ${d.trim()}`] });
      });
      logProc.on("error", (err) => {
        if (e.sender && !e.sender.isDestroyed()) {
          e.sender.send("adb:log:end", { error: err.code === "ENOENT" ? "adb not found on PATH" : err.message });
        }
        logProc = null;
      });
      logProc.on("close", () => {
        if (e.sender && !e.sender.isDestroyed()) e.sender.send("adb:log:end", {});
        logProc = null;
      });
      resolve({ ok: true });
    };
    // `logcat -c` can't run while a reader is attached, so clear first, then attach.
    if (clear) execFile("adb", ["logcat", "-c"], { timeout: 8000 }, begin);
    else begin();
  });
});

ipcMain.handle("adb:logStop", () => { stopLogcat(); return { ok: true }; });

// Don't leave an orphaned adb process behind when the window goes away.
app.on("before-quit", stopLogcat);
app.on("window-all-closed", stopLogcat);
