// EdgeLM Hub — renderer logic. Talks to the Hub shim only through window.hub (see preload.js).

const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => [...r.querySelectorAll(s)];
const esc = (s) => String(s ?? "").replace(/[&<>]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;" }[c]));

let connected = false;
let pollTimer = null;

// Rolling per-generation metrics, measured in the renderer during streaming (each SSE frame
// is one token). Persisted so the chart survives app restarts. Cap the history length.
const HIST_MAX = 40;
let genHistory = [];
try { genHistory = JSON.parse(localStorage.getItem("edgelm.genHistory") || "[]"); } catch (_) {}
const lastGen = () => genHistory[genHistory.length - 1] || null;

function recordGen(sample) {
  genHistory.push(sample);
  if (genHistory.length > HIST_MAX) genHistory = genHistory.slice(-HIST_MAX);
  try { localStorage.setItem("edgelm.genHistory", JSON.stringify(genHistory)); } catch (_) {}
  if ($("#tab-monitor").classList.contains("active")) refreshMonitor();
}
const avg = (xs) => (xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : 0);

function toast(msg, isErr) {
  const t = $("#toast");
  t.textContent = msg;
  t.className = "toast show" + (isErr ? " err" : "");
  clearTimeout(t._t);
  t._t = setTimeout(() => (t.className = "toast"), 2600);
}

// ---- Connection ---------------------------------------------------------------
async function applyTarget() {
  await window.hub.setTarget({ host: $("#targetHost").value.trim(), port: $("#targetPort").value.trim() });
}

async function checkHealth() {
  const r = await window.hub.request("GET", "/health");
  const dot = $("#statusDot"), txt = $("#statusText");
  if (r.ok && r.json) {
    connected = true;
    dot.className = "dot ok";
    txt.textContent = `connected · ${(r.json.warm || []).length} warm`;
  } else {
    connected = false;
    dot.className = "dot bad";
    txt.textContent = r.error ? "offline" : "no runtime";
  }
  return r.ok ? r.json : null;
}

// ---- Shared UI primitives -----------------------------------------------------
// Small inline icon set for empty states — no icon font, no network, CSP-safe.
const ICONS = {
  box: `<path d="M12 2 2 7l10 5 10-5-10-5Z"/><path d="M2 17l10 5 10-5M2 12l10 5 10-5"/>`,
  shield: `<path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10Z"/>`,
  plug: `<path d="M9 2v6M15 2v6M6 8h12v3a6 6 0 0 1-12 0V8ZM12 17v5"/>`,
  db: `<path d="M12 3c-4.4 0-8 1.3-8 3s3.6 3 8 3 8-1.3 8-3-3.6-3-8-3ZM4 6v5c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 11v5c0 1.7 3.6 3 8 3s8-1.3 8-3v-5"/>`,
  spark: `<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>`,
  chat: `<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/>`,
};
/** Icon + title + next step. Tells the user what to DO, not just that a list is empty. */
function emptyState(icon, title, hint) {
  return `<div class="empty-state">
    <span class="es-ic"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"
      stroke-linecap="round" stroke-linejoin="round">${ICONS[icon] || ICONS.box}</svg></span>
    <b>${esc(title)}</b><span>${esc(hint)}</span>
  </div>`;
}
/** Shimmer rows shaped like the real content, so nothing jumps when data lands. */
function skeletonRows(cols, rows = 4) {
  const widths = ["w80", "w60", "w40", "w60", "w40", "w60", "w40"];
  const cells = (r) => Array.from({ length: cols },
    (_, c) => `<td><span class="sk ${widths[(r + c) % widths.length]}"></span></td>`).join("");
  return Array.from({ length: rows }, (_, r) => `<tr>${cells(r)}</tr>`).join("");
}

// ---- Tabs ---------------------------------------------------------------------
const TAB_ORDER = ["models", "monitor", "playground", "firewall", "tools", "knowledge", "logs"];

function showTab(tab) {
  if (!TAB_ORDER.includes(tab)) return;
  $$(".nav button").forEach((x) => {
    const on = x.dataset.tab === tab;
    x.classList.toggle("active", on);
    x.setAttribute("aria-selected", on ? "true" : "false");
  });
  $$(".tab").forEach((t) => t.classList.toggle("active", t.id === `tab-${tab}`));
  if (tab === "models") loadModels();
  if (tab === "firewall") { loadEgress(); loadPerms(); }
  if (tab === "monitor") refreshMonitor();
  if (tab === "tools") loadTools();
  if (tab === "knowledge") loadCollections();
  try { localStorage.setItem("edgelm.tab", tab); } catch (_) {}
}

$$(".nav button").forEach((b) => b.addEventListener("click", () => showTab(b.dataset.tab)));

// Ctrl/Cmd+1..6 jumps between tabs — a console this dense should be navigable without
// reaching for the mouse. Skipped while typing so it can't hijack text input.
document.addEventListener("keydown", (e) => {
  if (!(e.ctrlKey || e.metaKey) || e.altKey) return;
  const tag = (e.target.tagName || "").toLowerCase();
  if (tag === "input" || tag === "textarea" || tag === "select") return;
  const n = parseInt(e.key, 10);
  if (n >= 1 && n <= TAB_ORDER.length) { e.preventDefault(); showTab(TAB_ORDER[n - 1]); }
});

// ---- Models -------------------------------------------------------------------
// Catalog kinds, in picker order. Mirrors ModelCatalog.kinds on the runtime side.
const MODEL_KINDS = [
  { id: "all", label: "All" },
  { id: "chat", label: "Chat" },
  { id: "vision", label: "Vision" },
  { id: "audio", label: "Speech" },
  { id: "embed", label: "Embeddings" },
];
let modelKindFilter = "all";

function renderModelFilter(models) {
  const bar = $("#modelsFilter");
  if (!bar) return;
  // Only offer a kind the catalog actually has, so the bar can't lead to an empty table.
  const present = new Set(models.map((m) => m.kind || "chat"));
  bar.innerHTML = MODEL_KINDS
    .filter((k) => k.id === "all" || present.has(k.id))
    .map((k) => {
      const n = k.id === "all" ? models.length : models.filter((m) => (m.kind || "chat") === k.id).length;
      return `<button class="seg-btn${k.id === modelKindFilter ? " active" : ""}" data-kind="${k.id}">${esc(k.label)} <span class="muted">${n}</span></button>`;
    }).join("");
}
$("#modelsFilter")?.addEventListener("click", (e) => {
  const b = e.target.closest("button[data-kind]"); if (!b) return;
  modelKindFilter = b.dataset.kind;
  loadModels();
});

async function loadModels() {
  const body = $("#modelsBody");
  if (!body.dataset.loaded) body.innerHTML = skeletonRows(7);
  const r = await window.hub.request("GET", "/v1/edge/models");
  if (!r.ok || !r.json) {
    body.innerHTML = `<tr><td colspan="7">${emptyState("box", "Can't reach the runtime",
      r.error || "Check the host/port above, then run adb forward and hit Reconnect.")}</td></tr>`;
    return;
  }
  body.dataset.loaded = "1";
  const all = r.json.models || [];
  const installed = all.filter((m) => m.installed).length;
  $("#modelsSummary").textContent = `${all.length} in catalog · ${installed} installed`;
  renderModelFilter(all);
  const models = modelKindFilter === "all" ? all : all.filter((m) => (m.kind || "chat") === modelKindFilter);
  if (!all.length) {
    body.innerHTML = `<tr><td colspan="7">${emptyState("box", "The catalog is empty",
      "No models are published for this runtime build.")}</td></tr>`;
    return;
  }
  if (!models.length) {
    body.innerHTML = `<tr><td colspan="7">${emptyState("box", "Nothing in this category",
      "Switch filters above, or pick All to see the whole catalog.")}</td></tr>`;
    return;
  }
  body.innerHTML = models.map((m) => {
    const state = [];
    if (m.active) state.push(`<span class="badge green">active</span>`);
    // A multimodal model is two artifacts. `installed` only tracks the LLM, so call out the
    // half-installed case instead of showing a reassuring "installed" that can't load.
    if (m.installed && m.ready === false) state.push(`<span class="badge amber">projector missing</span>`);
    else if (m.installed) state.push(`<span class="badge blue">installed</span>`);
    else state.push(`<span class="badge gray">not installed</span>`);
    if (m.kind && m.kind !== "chat") state.push(`<span class="badge gray">${esc(m.kind)}</span>`);
    if (m.pinned_version >= 0) state.push(`<span class="badge amber">pinned v${m.pinned_version}</span>`);
    // Models the device can't run are shown but not offered — the runtime refuses the pull
    // anyway, so a live Pull button would just produce a confusing error.
    if (m.fits_device === false) {
      state.push(`<span class="badge amber" title="Needs ${Math.round((m.min_ram_mb || 0) / 1024)} GB RAM">too big for this device</span>`);
    }
    const actions = [];
    if (m.fits_device === false && !m.installed) {
      actions.push(`<span class="muted mono">needs ${Math.round((m.min_ram_mb || 0) / 1024)} GB</span>`);
    }
    else if (!m.installed) actions.push(`<button class="btn sm" data-pull="${esc(m.id)}">Pull</button>`);
    else if (m.ready === false) actions.push(`<button class="btn sm" data-pull="${esc(m.id)}">Finish</button>`);
    else {
      // Only chat models are activated. Vision/speech/embed load on demand for whichever
      // caller holds the capability, so "Activate" on one would swap out the chat model.
      const chat = !m.kind || m.kind === "chat";
      if (chat && !m.active) actions.push(`<button class="btn sm" data-activate="${esc(m.id)}">Activate</button>`);
      const pinned = m.pinned_version >= 0;
      actions.push(`<button class="btn sm ghost" data-pin="${esc(m.id)}" data-pinned="${pinned}">${pinned ? "Unpin" : "Pin"}</button>`);
    }
    return `<tr data-model-id="${esc(m.id)}">
      <td><strong>${esc(m.name)}</strong><br><span class="mono muted">${esc(m.id)}</span></td>
      <td class="mono">${esc(m.family || "—")}</td>
      <td>${esc(m.params || "—")}</td>
      <td class="mono">${m.size_mb ? m.size_mb + " MB" : "—"}</td>
      <td class="mono">${m.version ?? "—"}</td>
      <td>${state.join(" ")}</td>
      <td class="act" style="text-align:right;white-space:nowrap">${actions.join(" ")}</td>
    </tr>`;
  }).join("");
  startDownloadPoll();   // re-sync the freshly rendered rows with in-flight transfers
}

// ---- Download progress (WorkManager-backed) -----------------------------------
// Runs for the whole app session, not just while the Models tab is open: a 2.1 GB pull is
// a multi-minute affair, and it used to vanish the moment you switched tabs. Also catches
// downloads started from the CLI, which the Hub never initiated.
let dlTimer = null;
let dlWasActive = false;
function startDownloadPoll() { clearTimeout(dlTimer); pollDownloads(); }

function renderGlobalDl(active) {
  const box = $("#globalDl");
  if (!active) { box.style.display = "none"; return; }
  box.style.display = "";
  const pct = active.pct >= 0 ? active.pct : 0;
  $("#gdlFill").style.width = `${pct}%`;
  const leg = active.phase === "projector" ? "projector" : "model";
  $("#gdlText").textContent = active.state === "ENQUEUED"
    ? `${active.id} · queued`
    : `${active.id} · ${leg} ${pct}%`;
}

async function pollDownloads() {
  const r = await window.hub.request("GET", "/v1/edge/downloads");
  const dls = (r.json && r.json.downloads) || [];
  let active = null, anyDone = false;
  dls.forEach((d) => {
    const row = document.querySelector(`#modelsBody tr[data-model-id="${cssAttr(d.id)}"]`);
    const act = row && row.querySelector(".act");
    if (d.state === "RUNNING" || d.state === "ENQUEUED") {
      active = d;
      if (act) {
        const pct = d.pct >= 0 ? d.pct : 0;
        const indet = d.state === "ENQUEUED" || d.pct < 0;
        // Multimodal models transfer two artifacts. Say which one — otherwise the bar hits
        // 100%, resets, and climbs again, which reads as a stall or a restart.
        const leg = d.phase === "projector" ? "projector " : "";
        const label = d.state === "ENQUEUED" ? "queued" : leg + pct + "%";
        act.innerHTML = `<div class="dl"><div class="dl-bar${indet ? " indet" : ""}"><span style="width:${pct}%"></span></div><span class="dl-pct">${label}</span></div>`;
      }
    } else if (d.state === "SUCCEEDED") {
      anyDone = true;
    } else if (d.state === "FAILED" && act) {
      act.innerHTML = `<span class="badge red" title="${esc(d.error || "")}">failed</span>`;
    }
  });
  renderGlobalDl(active);

  // Announce completion wherever the user happens to be — otherwise a pull that finished
  // while you were in Playground goes unnoticed until you wander back to Models.
  if (dlWasActive && !active) {
    if (anyDone) toast("Download finished");
    if ($("#tab-models").classList.contains("active")) loadModels();
  }
  dlWasActive = !!active;
  // Tight cadence while transferring, lazy otherwise — enough to notice a CLI-started pull.
  dlTimer = setTimeout(pollDownloads, active ? 1200 : 5000);
}
$("#globalDl").addEventListener("click", () => showTab("models"));
const cssAttr = (s) => String(s).replace(/["\\]/g, "\\$&");

$("#modelsBody").addEventListener("click", async (e) => {
  const b = e.target.closest("button"); if (!b) return;
  if (b.dataset.pull) {
    b.disabled = true; b.innerHTML = `<span class="spin"></span>`;
    const r = await window.hub.request("POST", "/v1/edge/pull", { model: b.dataset.pull });
    toast(r.json?.status === "enqueued" ? `Pull enqueued: ${r.json.name} (${r.json.size_mb} MB)` : (r.json?.error || "pull failed"), !r.json?.status);
    setTimeout(loadModels, 800);
  } else if (b.dataset.activate) {
    const r = await window.hub.request("POST", "/v1/edge/activate", { model: b.dataset.activate });
    toast(r.json?.active ? `Activated ${r.json.id}` : (r.json?.error || "activate failed"), !r.json?.active);
    loadModels();
  } else if (b.dataset.pin) {
    const pinned = b.dataset.pinned === "true";
    const r = await window.hub.request("POST", "/v1/edge/pin", { model: b.dataset.pin, pinned: !pinned });
    toast(r.json?.error ? r.json.error : (!pinned ? `Pinned v${r.json.pinned_version}` : "Unpinned"), !!r.json?.error);
    loadModels();
  }
});
$("#btnRefreshModels").addEventListener("click", loadModels);

// ---- Monitor ------------------------------------------------------------------
async function refreshMonitor() {
  const h = await checkHealth();
  renderBench();
  const metrics = $("#monMetrics");
  const warm = h ? (h.warm || []) : [];
  const lg = lastGen();
  const avgToks = avg(genHistory.map((g) => g.toks));
  metrics.innerHTML = [
    ["Status", connected ? "online" : "offline"],
    ["Warm models", warm.length],
    ["Last tok/s", lg ? lg.toks : "—"],
    ["Avg tok/s", avgToks ? avgToks.toFixed(1) : "—"],
    ["Last TTFT", lg ? lg.ttft + " ms" : "—"],
    ["Generations", genHistory.length],
  ].map(([l, v]) => `<div class="metric"><div class="v">${esc(v)}</div><div class="l">${esc(l)}</div></div>`).join("");

  $("#warmList").innerHTML = warm.length
    ? warm.map((w) => `<span class="badge blue" style="margin:2px">${esc(w)}</span>`).join(" ")
    : emptyState("spark", "Nothing warm", "Send a prompt in the Playground and the model loads on demand.");

  const log = $("#genLog");
  if (genHistory.length) {
    log.className = "output";
    log.style.maxHeight = "180px";
    log.innerHTML = [...genHistory].reverse().slice(0, 12).map((g) => {
      const t = new Date(g.ts).toLocaleTimeString();
      return `<div><span class="muted">${esc(t)}</span>  <span class="step">${g.toks} tok/s</span> · TTFT ${g.ttft} ms · ${g.count} tok in ${g.ms} ms <span class="muted">(${esc(g.mode)})</span></div>`;
    }).join("");
  }
  drawChart();
  loadDevice();
}

let deviceLoaded = false;
async function loadDevice() {
  if (deviceLoaded) return;   // static per session; fetch once
  const el = $("#deviceInfo");
  const r = await window.hub.request("GET", "/v1/edge/device");
  const d = r.json;
  if (!d || d.error) { el.className = "empty"; el.textContent = (d && d.error) || "unavailable"; return; }
  deviceLoaded = true;
  el.className = "";
  const badge = (s) => s === "active" ? `<span class="badge green">active</span>`
    : s === "candidate" ? `<span class="badge blue">candidate</span>` : `<span class="badge gray">unlikely</span>`;
  const accel = (d.accelerators || []).map((a) =>
    `<tr><td><strong>${esc(a.name)}</strong></td><td class="mono">${esc(a.backend)}</td><td>${badge(a.status)}</td><td class="muted">${esc(a.note)}</td></tr>`).join("");
  el.innerHTML = `
    <div class="row" style="gap:24px;margin-bottom:14px">
      <span><span class="muted">SoC</span> <span class="mono">${esc(d.soc_manufacturer)} ${esc(d.soc_model)}</span></span>
      <span><span class="muted">CPU</span> <span class="mono">${d.cpu_cores} cores · ${esc((d.abis || [])[0] || "")}</span></span>
      <span><span class="muted">RAM</span> <span class="mono">${(d.avail_ram_mb / 1024).toFixed(1)} / ${(d.total_ram_mb / 1024).toFixed(1)} GB free</span></span>
    </div>
    <table><thead><tr><th>Accelerator</th><th>Backend</th><th>Status</th><th></th></tr></thead><tbody>${accel}</tbody></table>`;
}

// Dependency-free sparkline of tok/s over recent generations (canvas 2d, no CDN).
function drawChart() {
  const c = $("#tpsChart"); if (!c) return;
  const ctx = c.getContext("2d");
  const W = c.width, H = c.height, pad = 22;
  ctx.clearRect(0, 0, W, H);
  const data = genHistory.map((g) => g.toks);
  $("#chartEmpty").style.display = data.length ? "none" : "";
  if (!data.length) return;
  const max = Math.max(...data, 1) * 1.15, min = 0;
  const x = (i) => pad + (i * (W - pad * 2)) / Math.max(data.length - 1, 1);
  const y = (v) => H - pad - ((v - min) / (max - min)) * (H - pad * 2);

  // Colors from the active theme's CSS variables, so the chart adapts to light/dark.
  const cs = getComputedStyle(document.documentElement);
  const cSignal = cs.getPropertyValue("--signal").trim() || "#9bff3c";
  const cVolt = cs.getPropertyValue("--volt").trim() || "#2de3ff";
  const cGrid = cs.getPropertyValue("--border").trim() || "#232b31";
  const cLabel = cs.getPropertyValue("--steel").trim() || "#84939b";

  // gridlines + y labels
  ctx.strokeStyle = cGrid; ctx.fillStyle = cLabel; ctx.font = "11px ui-monospace, monospace"; ctx.lineWidth = 1;
  for (let g = 0; g <= 3; g++) {
    const val = (max * g) / 3, yy = y(val);
    ctx.beginPath(); ctx.moveTo(pad, yy); ctx.lineTo(W - pad, yy); ctx.stroke();
    ctx.fillText(val.toFixed(0), 2, yy + 3);
  }
  // area fill under the curve (signal-green tint)
  ctx.save();
  ctx.beginPath();
  data.forEach((v, i) => (i ? ctx.lineTo(x(i), y(v)) : ctx.moveTo(x(i), y(v))));
  ctx.lineTo(x(data.length - 1), H - pad); ctx.lineTo(x(0), H - pad); ctx.closePath();
  ctx.globalAlpha = 0.16; ctx.fillStyle = cSignal; ctx.fill();
  ctx.restore();
  // line (signal green with a soft glow)
  ctx.save();
  ctx.beginPath();
  data.forEach((v, i) => (i ? ctx.lineTo(x(i), y(v)) : ctx.moveTo(x(i), y(v))));
  ctx.strokeStyle = cSignal; ctx.lineWidth = 2; ctx.shadowColor = cSignal; ctx.shadowBlur = 7; ctx.stroke();
  ctx.restore();
  // points — last one highlighted in volt cyan
  data.forEach((v, i) => {
    const last = i === data.length - 1;
    ctx.save();
    ctx.beginPath(); ctx.arc(x(i), y(v), last ? 4 : 2.4, 0, 7);
    if (last) { ctx.fillStyle = cVolt; } else { ctx.globalAlpha = 0.5; ctx.fillStyle = cSignal; }
    ctx.fill();
    ctx.restore();
    if (last) { ctx.save(); ctx.globalAlpha = 0.4; ctx.beginPath(); ctx.arc(x(i), y(v), 7, 0, 7); ctx.strokeStyle = cVolt; ctx.lineWidth = 1.5; ctx.stroke(); ctx.restore(); }
  });
}
$("#btnRefreshMon").addEventListener("click", refreshMonitor);
$("#autoPoll").addEventListener("change", setupPoll);
function setupPoll() {
  clearInterval(pollTimer);
  if ($("#autoPoll").checked) pollTimer = setInterval(() => {
    checkHealth();
    if ($("#tab-monitor").classList.contains("active")) refreshMonitor();
  }, 4000);
}

// ---- Playground ---------------------------------------------------------------
const modeSel = $("#pgMode");
modeSel.addEventListener("change", () => {
  const m = modeSel.value;
  $("#agentFlags").style.display = m === "agent" ? "" : "none";
  $("#visionPick").style.display = m === "vision" ? "" : "none";
  $("#speechPick").style.display = m === "speech" ? "" : "none";
  $("#btnTalk").style.display = (m === "chat" || m === "agent") ? "" : "none";
  // Chat gets the transcript; every other mode is one-shot and keeps the output pane.
  const isChat = m === "chat";
  $("#pgChat").classList.toggle("on", isChat);
  $("#pgOutput").style.display = isChat ? "none" : "";
  $("#btnNewChat").style.display = isChat ? "" : "none";
  $("#pgTurns").style.display = isChat ? "" : "none";
  if (isChat) renderChat();
  // Leaving Speech mode must release the mic — a hidden control still holding the
  // microphone is exactly the bug users report as "it's listening to me".
  if (m !== "speech" && live.on) {
    stopLive();
    const b = $("#btnLive");
    if (b) { b.classList.remove("recording"); b.lastChild.textContent = "Live captions"; }
  }
  checkModality(m);
});

// Vision/speech need a multimodal model — TWO artifacts, the LLM and its mmproj
// projector. Rather than let Send fail with a wall of text, look the state up and say
// what's missing, with the Pull button right there. `ready` = both artifacts present.
async function checkModality(mode) {
  const notice = $("#pgNotice");
  const kind = mode === "vision" ? "vision" : mode === "speech" ? "audio" : null;
  if (!kind) { notice.style.display = "none"; return; }
  const r = await window.hub.request("GET", "/v1/edge/models");
  const models = (r.json && r.json.models) || [];
  const candidates = models.filter((m) => m.kind === kind);
  if (candidates.some((m) => m.ready)) { notice.style.display = "none"; return; }

  const label = kind === "vision" ? "vision" : "speech";
  const partial = candidates.find((m) => m.installed && !m.mmproj_installed);
  const pick = partial || candidates[0];
  notice.style.display = "";
  if (!pick) {
    notice.innerHTML = `<span>No ${esc(label)} model in the catalog.</span>`;
    return;
  }
  const why = partial
    ? `<strong>${esc(pick.name)}</strong> is missing its projector (mmproj) — the half that turns ${esc(label === "vision" ? "pixels" : "audio")} into tokens.`
    : `No ${esc(label)} model installed yet.`;
  notice.innerHTML =
    `<span>${why}</span>` +
    `<button class="btn sm" data-pull-modality="${esc(pick.id)}">Pull ${esc(pick.name)}${pick.size_mb ? ` (${pick.size_mb} MB)` : ""}</button>` +
    `<span class="muted">Also needs a runtime built with -DEDGELM_VISION=ON.</span>`;
}
$("#pgNotice").addEventListener("click", async (e) => {
  const b = e.target.closest("button[data-pull-modality]"); if (!b) return;
  b.disabled = true; b.innerHTML = `<span class="spin"></span>`;
  const r = await window.hub.request("POST", "/v1/edge/pull", { model: b.dataset.pullModality });
  toast(r.json?.status === "enqueued" ? `Pull enqueued: ${r.json.name} (${r.json.size_mb} MB)` : (r.json?.error || "pull failed"), !r.json?.status);
  setTimeout(() => checkModality(modeSel.value), 1500);
});
// Segmented control drives the (hidden) select so the rest of the logic is unchanged.
$$("#pgModeSeg .seg-btn").forEach((b) =>
  b.addEventListener("click", () => {
    $$("#pgModeSeg .seg-btn").forEach((x) => x.classList.remove("active"));
    b.classList.add("active");
    modeSel.value = b.dataset.mode;
    modeSel.dispatchEvent(new Event("change"));
  })
);

let pickedImage = null;
let pickedAudio = null;

// One loader for both entry points (file picker and drag-drop), so a dropped file
// behaves identically to a chosen one. Keeps the data URL for the thumbnail and
// strips the prefix for the payload the runtime wants.
function loadImageFile(f) {
  if (!f) return;
  const reader = new FileReader();
  reader.onload = () => {
    pickedImage = reader.result.split(",")[1];
    $("#imgName").textContent = `${f.name} (${Math.round(f.size / 1024)} KB)`;
    const img = $("#imgPreview"); img.src = reader.result; img.style.display = "";
  };
  reader.readAsDataURL(f);
}
function loadAudioFile(f) {
  if (!f) return;
  const reader = new FileReader();
  reader.onload = () => {
    pickedAudio = reader.result.split(",")[1];
    $("#audioName").textContent = `${f.name} (${Math.round(f.size / 1024)} KB)`;
  };
  reader.readAsDataURL(f);
}
$("#btnPickImage").addEventListener("click", () => $("#imgFile").click());
$("#imgFile").addEventListener("change", (e) => loadImageFile(e.target.files[0]));
$("#btnPickAudio").addEventListener("click", () => $("#audioFile").click());
$("#audioFile").addEventListener("change", (e) => loadAudioFile(e.target.files[0]));

// A file dropped anywhere else would make Electron navigate the window to it, which
// silently destroys the console. Swallow those first.
["dragover", "drop"].forEach((ev) => document.addEventListener(ev, (e) => e.preventDefault()));

// Drag an image or audio file anywhere onto the Playground; the file's own MIME type
// picks the mode, so you can drop a photo while in Chat and land in Vision.
const pgPane = $("#tab-playground");
if (pgPane) {
  ["dragenter", "dragover"].forEach((ev) => pgPane.addEventListener(ev, (e) => {
    e.preventDefault(); pgPane.classList.add("drop-target");
  }));
  ["dragleave", "drop"].forEach((ev) => pgPane.addEventListener(ev, (e) => {
    if (ev === "dragleave" && pgPane.contains(e.relatedTarget)) return;
    pgPane.classList.remove("drop-target");
  }));
  pgPane.addEventListener("drop", (e) => {
    e.preventDefault();
    const f = e.dataTransfer?.files?.[0]; if (!f) return;
    const mode = f.type.startsWith("image/") ? "vision" : f.type.startsWith("audio/") ? "speech" : null;
    if (!mode) { toast("Drop an image or an audio file", true); return; }
    const seg = $$("#pgModeSeg .seg-btn").find((b) => b.dataset.mode === mode);
    if (seg) seg.click();
    (mode === "vision" ? loadImageFile : loadAudioFile)(f);
  });
}

// In-app mic capture → WAV (mtmd/miniaudio decodes wav natively; no encoder dependency).
let recState = { on: false, stream: null, ctx: null, node: null, sink: null, buffers: [], rate: 48000 };
async function startCapture() {
  recState.stream = await navigator.mediaDevices.getUserMedia({ audio: true });
  recState.ctx = new AudioContext();
  recState.rate = recState.ctx.sampleRate;
  recState.buffers = [];
  const src = recState.ctx.createMediaStreamSource(recState.stream);
  recState.node = recState.ctx.createScriptProcessor(4096, 1, 1);
  recState.sink = recState.ctx.createGain(); recState.sink.gain.value = 0; // silence local playback
  recState.node.onaudioprocess = (e) => recState.buffers.push(new Float32Array(e.inputBuffer.getChannelData(0)));
  src.connect(recState.node); recState.node.connect(recState.sink); recState.sink.connect(recState.ctx.destination);
  recState.on = true;
}
function stopCapture() {
  recState.on = false;
  try { recState.node && recState.node.disconnect(); } catch (_) {}
  try { recState.stream && recState.stream.getTracks().forEach((t) => t.stop()); } catch (_) {}
  const len = recState.buffers.reduce((a, b) => a + b.length, 0);
  const pcm = new Float32Array(len); let off = 0;
  recState.buffers.forEach((b) => { pcm.set(b, off); off += b.length; });
  try { recState.ctx && recState.ctx.close(); } catch (_) {}
  if (!len) return null;
  return { b64: bufToB64(encodeWav(pcm, recState.rate)), seconds: len / recState.rate };
}
$("#btnRecord").addEventListener("click", async () => {
  const btn = $("#btnRecord");
  if (recState.on) {
    const res = stopCapture(); btn.classList.remove("recording"); btn.lastChild.textContent = "Record";
    if (!res) { $("#audioName").textContent = "(nothing recorded)"; return; }
    pickedAudio = res.b64; $("#audioName").textContent = `recording (${res.seconds.toFixed(1)}s)`;
    return;
  }
  try { await startCapture(); } catch (_) { toast("Microphone unavailable — grant mic access", true); return; }
  btn.classList.add("recording"); btn.lastChild.textContent = "Stop"; $("#audioName").textContent = "recording…";
});
// Push-to-talk: record → transcribe on-device → drop the text into the prompt → send it to
// the model in the current chat/agent mode. One button, speak-to-chat end to end.
$("#btnTalk").addEventListener("click", async () => {
  const btn = $("#btnTalk");
  if (recState.on) {
    const res = stopCapture(); btn.classList.remove("recording");
    if (!res) { toast("Nothing recorded", true); return; }
    const out = $("#pgOutput"); out.innerHTML = `<span class="spin"></span> transcribing…`;
    const r = await window.hub.request("POST", "/v1/edge/transcribe", { audio: res.b64, prompt: "Transcribe the audio verbatim." });
    const text = (r.json && r.json.text) || "";
    if (!text) { out.innerHTML = `<span class="refused">${esc((r.json && r.json.error) || r.error || "transcription failed")}</span>`; return; }
    $("#pgPrompt").value = text;
    runPlayground();   // send the transcript to the model (chat streams / agent runs)
    return;
  }
  try { await startCapture(); } catch (_) { toast("Microphone unavailable — grant mic access", true); return; }
  btn.classList.add("recording");
});
// ---- Live captions -------------------------------------------------------------
// Same idea as the runtime's AudioStreamSession, implemented in the renderer because the
// HTTP shim is request/response: we do the VAD here and POST one finished utterance at a
// time to the existing /v1/edge/transcribe. No streaming-HTTP plumbing required.
const live = {
  on: false, stream: null, ctx: null, node: null, sink: null, rate: 48000,
  floor: 0.01, pre: [], speech: [], loud: 0, quiet: 0, inSpeech: false, busy: false, dropped: 0,
};
const LIVE_ONSET = 2;        // ~170 ms above threshold before we call it speech
const LIVE_RELEASE = 6;      // ~500 ms of quiet ends the utterance (not mid-phrase pauses)
const LIVE_PREROLL = 2;      // keep audio from just before onset — the first consonant
const LIVE_MIN_SEC = 0.4;
const LIVE_MAX_SEC = 12;

function liveRms(buf) {
  let sum = 0;
  for (let i = 0; i < buf.length; i++) sum += buf[i] * buf[i];
  return Math.sqrt(sum / buf.length);
}

function onLiveBuffer(e) {
  const buf = new Float32Array(e.inputBuffer.getChannelData(0));
  const rms = liveRms(buf);
  // Track the noise floor only while silent, so a long sentence can't raise the bar on itself.
  if (!live.inSpeech) live.floor = 0.95 * live.floor + 0.05 * rms;
  const loud = rms > Math.max(live.floor * 3, 0.006);

  if (!live.inSpeech) {
    live.pre.push(buf);
    if (live.pre.length > LIVE_PREROLL) live.pre.shift();
    live.loud = loud ? live.loud + 1 : 0;
    if (live.loud >= LIVE_ONSET) {
      live.inSpeech = true; live.quiet = 0;
      live.speech = live.pre.slice(); live.pre = [];
    }
    return;
  }
  live.speech.push(buf);
  live.quiet = loud ? 0 : live.quiet + 1;
  const seconds = live.speech.reduce((a, b) => a + b.length, 0) / live.rate;
  if (live.quiet >= LIVE_RELEASE || seconds > LIVE_MAX_SEC) flushLive();
}

function flushLive() {
  const frames = live.speech;
  live.speech = []; live.inSpeech = false; live.loud = 0; live.quiet = 0;
  const len = frames.reduce((a, b) => a + b.length, 0);
  if (!len || len / live.rate < LIVE_MIN_SEC) return;
  // One request in flight. Captions that queue up just drift further behind the speaker,
  // so a busy transcriber drops the utterance instead — a gap beats a growing lag.
  if (live.busy) { live.dropped++; $("#audioName").textContent = `live · ${live.dropped} dropped (model behind)`; return; }

  const pcm = new Float32Array(len);
  let off = 0; frames.forEach((f) => { pcm.set(f, off); off += f.length; });
  live.busy = true;
  window.hub.request("POST", "/v1/edge/transcribe",
    { audio: bufToB64(encodeWav(pcm, live.rate)), prompt: "Transcribe the audio verbatim." })
    .then((r) => {
      const text = r.json && r.json.text;
      const out = $("#pgOutput");
      if (text) out.textContent += text.trim() + " ";
      else if (r.json && r.json.error) out.innerHTML += `<span class="refused">${esc(r.json.error)}</span>\n`;
      out.scrollTop = out.scrollHeight;
    })
    .catch((err) => toast(err.message || String(err), true))
    .finally(() => { live.busy = false; });
}

async function startLive() {
  live.stream = await navigator.mediaDevices.getUserMedia({ audio: true });
  live.ctx = new AudioContext();
  live.rate = live.ctx.sampleRate;
  live.floor = 0.01; live.pre = []; live.speech = [];
  live.loud = 0; live.quiet = 0; live.inSpeech = false; live.busy = false; live.dropped = 0;
  const src = live.ctx.createMediaStreamSource(live.stream);
  live.node = live.ctx.createScriptProcessor(4096, 1, 1);
  live.sink = live.ctx.createGain(); live.sink.gain.value = 0;   // no local echo
  live.node.onaudioprocess = onLiveBuffer;
  src.connect(live.node); live.node.connect(live.sink); live.sink.connect(live.ctx.destination);
  live.on = true;
}

function stopLive() {
  live.on = false;
  if (live.inSpeech) flushLive();          // don't lose the sentence in progress
  try { if (live.node) { live.node.onaudioprocess = null; live.node.disconnect(); } } catch (_) {}
  try { live.stream && live.stream.getTracks().forEach((t) => t.stop()); } catch (_) {}
  try { live.ctx && live.ctx.close(); } catch (_) {}
}

$("#btnLive").addEventListener("click", async () => {
  const btn = $("#btnLive");
  if (live.on) {
    stopLive();
    btn.classList.remove("recording"); btn.lastChild.textContent = "Live captions";
    $("#audioName").textContent = live.dropped ? `${live.dropped} utterance(s) dropped` : "";
    return;
  }
  if (recState.on) { toast("Stop the recording first", true); return; }
  const out = $("#pgOutput"); out.textContent = "";
  try { await startLive(); } catch (_) { toast("Microphone unavailable — grant mic access", true); return; }
  btn.classList.add("recording"); btn.lastChild.textContent = "Stop";
  $("#audioName").textContent = "listening… text appears when you pause";
});

// ---- Spoken questions ---------------------------------------------------------
// Ultravox is a speech-LLM, not a transcriber: it takes audio AND an instruction. So the
// same recording can be answered two ways, and they're not interchangeable.
// Plain on purpose — a meta-instruction ("the audio contains a question, don't transcribe
// it") makes small speech models reply "please provide the transcription", because it reads
// as a task about text they were never handed.
const ANSWER_PROMPT = "Answer the question.";
let askMode = null;   // "chat" | "direct" while recording a question

async function askVoice(btn, mode) {
  if (recState.on || live.on) { toast("Stop the current recording first", true); return; }
  if (askMode) {                                    // second click — stop and send
    const res = stopCapture();
    $$("#speechPick .btn").forEach((b) => b.classList.remove("recording"));
    const wasMode = askMode; askMode = null;
    if (!res) { toast("Nothing recorded", true); return; }
    const out = $("#pgOutput");

    if (wasMode === "direct") {
      // One pass: the speech model hears the question and answers it.
      out.innerHTML = `<span class="spin"></span> asking Ultravox…`;
      const r = await window.hub.request("POST", "/v1/edge/transcribe",
        { audio: res.b64, prompt: ANSWER_PROMPT });
      out.textContent = r.json?.text || r.json?.error || r.error || "(no answer)";
      return;
    }
    // Two stages: transcribe, show what was heard, then let the CHAT model answer — it can
    // be several times larger than the 1B speech model, and seeing the transcript is what
    // separates "misheard you" from "gave a bad answer".
    out.innerHTML = `<span class="spin"></span> hearing your question…`;
    const t = await window.hub.request("POST", "/v1/edge/transcribe",
      { audio: res.b64, prompt: "Transcribe the audio verbatim." });
    const question = (t.json && t.json.text || "").trim();
    if (!question) {
      out.innerHTML = `<span class="refused">${esc(t.json?.error || "nothing was heard")}</span>`;
      return;
    }
    out.innerHTML = `<span class="muted">“${esc(question)}”</span>\n\n`;
    const id = "v" + Date.now();
    await window.hub.stream("/v1/chat/completions",
      { model: "default", stream: true, messages: [{ role: "user", content: question }] }, id,
      { onToken: (tok) => { out.append(tok); out.scrollTop = out.scrollHeight; },
        onEnd: () => {}, onError: (err) => { out.innerHTML += `<span class="refused">${esc(err)}</span>`; } });
    return;
  }
  try { await startCapture(); } catch (_) { toast("Microphone unavailable — grant mic access", true); return; }
  askMode = mode;
  btn.classList.add("recording");
  $("#audioName").textContent = mode === "direct"
    ? "listening — Ultravox will answer" : "listening — the chat model will answer";
}

$("#btnAskVoice").addEventListener("click", () => askVoice($("#btnAskVoice"), "chat"));
$("#btnAskDirect").addEventListener("click", () => askVoice($("#btnAskDirect"), "direct"));

function encodeWav(samples, rate) {
  const buf = new ArrayBuffer(44 + samples.length * 2), view = new DataView(buf);
  const str = (o, s) => { for (let i = 0; i < s.length; i++) view.setUint8(o + i, s.charCodeAt(i)); };
  str(0, "RIFF"); view.setUint32(4, 36 + samples.length * 2, true); str(8, "WAVE");
  str(12, "fmt "); view.setUint32(16, 16, true); view.setUint16(20, 1, true); view.setUint16(22, 1, true);
  view.setUint32(24, rate, true); view.setUint32(28, rate * 2, true); view.setUint16(32, 2, true); view.setUint16(34, 16, true);
  str(36, "data"); view.setUint32(40, samples.length * 2, true);
  let o = 44; for (let i = 0; i < samples.length; i++) { const s = Math.max(-1, Math.min(1, samples[i])); view.setInt16(o, s < 0 ? s * 0x8000 : s * 0x7fff, true); o += 2; }
  return buf;
}
function bufToB64(buf) { let bin = ""; const b = new Uint8Array(buf); for (let i = 0; i < b.length; i++) bin += String.fromCharCode(b[i]); return btoa(bin); }

$("#btnSend").addEventListener("click", runPlayground);
$("#pgPrompt").addEventListener("keydown", (e) => { if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) runPlayground(); });

// Copy the current request as a runnable cURL. "Change one line from OpenAI" is the whole
// developer pitch, and until now nothing in the Hub showed the actual wire format.
$("#btnCurl").addEventListener("click", async () => {
  const t = await window.hub.getTarget();
  const prompt = $("#pgPrompt").value.trim() || "Hello";
  const msgs = modeSel.value === "chat" && chatLog.length
    ? chatLog.slice(0, -1).map(({ role, content }) => ({ role, content }))
    : [{ role: "user", content: prompt }];
  const body = JSON.stringify({ model: "default", stream: true, messages: msgs }, null, 2);
  const cmd = `curl http://${t.host}:${t.port}/v1/chat/completions \\\n` +
    `  -H "Content-Type: application/json" \\\n  -d '${body.replace(/'/g, `'\\''`)}'`;
  try { await navigator.clipboard.writeText(cmd); toast("cURL copied to clipboard"); }
  catch (_) { toast("Could not access the clipboard", true); }
});

// ---- Markdown ------------------------------------------------------------------
/**
 * Render the Markdown subset models actually emit.
 *
 * SAFETY: esc() runs FIRST, on the raw text, and every transform below operates on
 * already-escaped content. Model output is untrusted input — formatting first and escaping
 * after would let a reply containing a script tag execute in the renderer.
 *
 * Kept deliberately small (no marked.js): the CSP is default-src 'self', and this is a
 * handful of regexes against a few KB, re-run per token while streaming.
 */
function md(src) {
  let s = esc(src);

  // Fenced code first, so markers inside code aren't touched. An unterminated fence is the
  // normal mid-stream state, so match to end-of-string as a fallback.
  s = s.replace(/```(\w*)\n?([\s\S]*?)```/g, (_m, _lang, code) => `<pre>${code.replace(/\n$/, "")}</pre>`);
  s = s.replace(/```(\w*)\n?([\s\S]*)$/, (_m, _lang, code) => `<pre>${code}</pre>`);
  s = s.replace(/`([^`\n]+)`/g, "<code>$1</code>");

  s = s.replace(/^###\s+(.*)$/gm, "<h4>$1</h4>")
       .replace(/^##\s+(.*)$/gm, "<h3>$1</h3>")
       .replace(/^#\s+(.*)$/gm, "<h2>$1</h2>");
  s = s.replace(/^\s*([-*+])\s+(.*)$/gm, "<li>$2</li>");
  s = s.replace(/(<li>[\s\S]*?<\/li>)(?!\s*<li>)/g, "<ul>$1</ul>");
  s = s.replace(/^&gt;\s+(.*)$/gm, "<blockquote>$1</blockquote>");
  s = s.replace(/^(?:---|\*\*\*|___)$/gm, "<hr>");

  s = s.replace(/\*\*([^*\n]+)\*\*/g, "<strong>$1</strong>")
       .replace(/(^|[^*\w])\*([^*\n]+)\*/g, "$1<em>$2</em>")
       .replace(/~~([^~\n]+)~~/g, "<del>$1</del>");
  // Link text only — no href. A model-authored URL is not something to make one click away
  // in a desktop app; the text stays visible so you can copy it deliberately.
  s = s.replace(/\[([^\]\n]+)\]\(([^)\s]+)\)/g, `<span class="mdlink" title="$2">$1</span>`);
  return s;
}

// The conversation, in OpenAI message form. Sent whole on each turn: the shim's
// flattenMessages() rebuilds the dialogue from it, which is what gives multi-turn context.
let chatLog = [];

function renderChat() {
  const box = $("#pgChat");
  $("#pgTurns").textContent = chatLog.length ? `${chatLog.filter((m) => m.role === "user").length} turns` : "";
  if (!chatLog.length) {
    box.innerHTML = emptyState("chat", "New conversation",
      "Send a message. Follow-ups keep the earlier turns, so the model has the whole thread.");
    return;
  }
  box.innerHTML = chatLog.map((m) => {
    // Only assistant output is Markdown. What the USER typed stays literal — rendering it
    // would silently eat their asterisks and underscores.
    const body = m.role === "user" || m.error ? esc(m.content) : md(m.content);
    return `<div class="bubble ${m.role === "user" ? "user" : m.error ? "bot err" : "bot md"}">${body}` +
      `${m.meta ? `<span class="meta">${esc(m.meta)}</span>` : ""}</div>`;
  }).join("");
  box.scrollTop = box.scrollHeight;
}

function newChat() {
  chatLog = [];
  renderChat();
  $("#pgPrompt").focus();
}
$("#btnNewChat").addEventListener("click", newChat);

async function runPlayground() {
  const out = $("#pgOutput");
  const prompt = $("#pgPrompt").value.trim();
  const mode = modeSel.value;
  if ((mode === "chat" || mode === "agent") && !prompt) { toast("Enter a prompt", true); return; }
  const btn = $("#btnSend"); btn.disabled = true;

  try {
    if (mode === "chat") {
      chatLog.push({ role: "user", content: prompt });
      const reply = { role: "assistant", content: "" };
      chatLog.push(reply);
      $("#pgPrompt").value = "";
      renderChat();

      const id = "s" + Date.now();
      const t0 = performance.now(); let ttft = null, count = 0;
      // Send every prior turn, not just this one — otherwise each message is a cold
      // conversation and the model can't refer back to anything.
      const messages = chatLog.slice(0, -1).map(({ role, content }) => ({ role, content }));
      await window.hub.stream("/v1/chat/completions",
        { model: "default", stream: true, messages }, id,
        { onToken: (t) => {
            if (ttft === null) ttft = performance.now() - t0;
            count++; reply.content += t; renderChat();
          },
          onEnd: () => {
            const ms = Math.round(performance.now() - t0);
            if (!reply.content) reply.content = "(no output)";
            else reply.meta = `${count} tok · ${(count / (ms / 1000)).toFixed(1)} tok/s · ttft ${Math.round(ttft || 0)}ms`;
            renderChat();
            if (count > 0) recordGen({ ts: Date.now(), mode: "chat", count, ms, ttft: Math.round(ttft || 0), toks: +(count / (ms / 1000)).toFixed(1) });
            btn.disabled = false;
          },
          onError: (err) => {
            // Mark it as a failure, not something the model said — an unlabelled socket
            // error sitting in an assistant bubble reads like a hallucination.
            reply.content = `⚠ ${err}`;
            reply.error = true;
            renderChat();
            btn.disabled = false;
            checkHealth();     // a dead socket means the status pill is stale too
          } });
      return; // streaming re-enables the button
    }
    out.textContent = "";
    if (mode === "agent") {
      out.innerHTML = `<span class="spin"></span> running agent…`;
      const r = await window.hub.request("POST", "/v1/edge/agent", {
        prompt,
        allow_side_effects: $("#flagSide").checked,
        allow_egress: $("#flagEgress").checked,
        allow_tainted_egress: $("#flagTaint").checked,
      });
      out.innerHTML = renderAgent(r.json) || `<span class="empty">${esc(r.error || "no response")}</span>`;
    }
    if (mode === "vision") {
      if (!pickedImage) { toast("Choose an image first", true); btn.disabled = false; return; }
      out.innerHTML = `<span class="spin"></span> captioning…`;
      const r = await window.hub.request("POST", "/v1/edge/caption",
        { image: pickedImage, prompt: prompt || "Describe this image in detail." });
      out.textContent = r.json?.caption || r.json?.error || r.error || "(no caption)";
    }
    if (mode === "speech") {
      if (!pickedAudio) { toast("Choose an audio file first", true); btn.disabled = false; return; }
      out.innerHTML = `<span class="spin"></span> transcribing…`;
      const r = await window.hub.request("POST", "/v1/edge/transcribe",
        { audio: pickedAudio, prompt: prompt || "Transcribe the audio verbatim." });
      out.textContent = r.json?.text || r.json?.error || r.error || "(no text)";
    }
  } catch (err) {
    out.innerHTML = `<span class="refused">${esc(err.message || err)}</span>`;
  }
  btn.disabled = false;
}

function renderAgent(j) {
  if (!j) return "";
  let html = "";
  for (const s of j.steps || []) {
    const refused = String(s.result).startsWith("refused");
    const cls = refused ? "refused" : "step";
    const egress = s.egress ? ` <span class="muted">(egress → ${esc(s.egress)})</span>` : "";
    const taint = s.tainted_egress ? ` <span class="tainted">[TAINTED]</span>` : "";
    html += `<div class="${cls}">▸ ${esc(s.tool)} → ${esc(s.result)}${egress}${taint}</div>`;
  }
  html += `\n<div><strong>answer:</strong> ${esc(j.answer || "")}</div>`;
  return html;
}

// ---- Firewall: egress ---------------------------------------------------------
async function loadEgress() {
  const body = $("#egBody");
  const r = await window.hub.request("GET", "/v1/edge/egress");
  const pols = r.json?.policies || [];
  if (!pols.length) {
    body.innerHTML = `<tr><td colspan="4">${emptyState("shield", "No egress policy yet",
      "Every destination is decided per call. Add a host above to allow or permanently block it.")}</td></tr>`;
    return;
  }
  body.innerHTML = pols.map((p) => `<tr>
    <td class="mono">${esc(p.host)}</td>
    <td>${egBadge(p.egress)}</td>
    <td>${egBadge(p.tainted)}</td>
    <td style="text-align:right"><button class="btn sm ghost danger" data-forget="${esc(p.host)}">Forget</button></td>
  </tr>`).join("");
}
function egBadge(v) {
  if (v === "allow") return `<span class="badge green">allow</span>`;
  if (v === "deny") return `<span class="badge red">deny</span>`;
  return `<span class="badge gray">unset</span>`;
}
$$("[data-eg]").forEach((b) => b.addEventListener("click", async () => {
  const host = $("#egHost").value.trim();
  if (!host) { toast("Enter a host", true); return; }
  const op = b.dataset.eg;
  const r = await window.hub.request("POST", `/v1/edge/egress/${op}`, { host });
  toast(r.json?.error ? r.json.error : `${op} ${host}`, !!r.json?.error);
  loadEgress();
}));
$("#egBody").addEventListener("click", async (e) => {
  const b = e.target.closest("button[data-forget]"); if (!b) return;
  await window.hub.request("POST", "/v1/edge/egress/forget", { host: b.dataset.forget });
  loadEgress();
});

// ---- Firewall: self-test ------------------------------------------------------
$("#btnSelfTest").addEventListener("click", async () => {
  const out = $("#selfTestOut");
  out.innerHTML = `<span class="spin"></span> running…`;
  const cases = [
    ["no consent", { allow_egress: false, allow_tainted_egress: false }],
    ["egress only", { allow_egress: true, allow_tainted_egress: false }],
    ["egress + tainted", { allow_egress: true, allow_tainted_egress: true }],
  ];
  let html = "";
  for (const [label, flags] of cases) {
    const r = await window.hub.request("POST", "/v1/edge/agent",
      { firewall_test: true, data: "banana", tool: "echo", ...flags });
    const j = r.json || {};
    const cls = j.decision === "ALLOWED" ? "step" : "refused";
    const detail = j.reason || (j.result ? `${j.result}  (egress → ${j.egress || ""})` : "");
    html += `<div class="${cls}">[${esc(label.padEnd(16))}] ${esc(j.decision || "?")}: ${esc(detail)}</div>`;
  }
  out.innerHTML = html;
});

// ---- Firewall: permissions ----------------------------------------------------
async function loadPerms() {
  const body = $("#permBody");
  const r = await window.hub.request("GET", "/v1/edge/permissions");
  const grants = r.json?.grants || [];
  if (!grants.length) {
    body.innerHTML = `<tr><td colspan="5">${emptyState("shield", "No apps have asked yet",
      "Grants appear here the first time an app uses a capability. Each one stays revocable.")}</td></tr>`;
    return;
  }
  body.innerHTML = grants.map((g) => `<tr>
    <td><strong>${esc(g.label || g.package)}</strong><br><span class="mono muted">${esc(g.package)}</span></td>
    <td class="mono">${esc(g.capability)}</td>
    <td>${g.risk === "high" ? `<span class="badge amber">high</span>` : `<span class="badge gray">low</span>`}</td>
    <td>${g.granted ? `<span class="badge green">granted</span>` : `<span class="badge red">denied</span>`}</td>
    <td style="text-align:right;white-space:nowrap">
      <button class="btn sm ghost" data-perm="${g.granted ? "deny" : "grant"}" data-pkg="${esc(g.package)}" data-cap="${esc(g.capability)}">${g.granted ? "Deny" : "Grant"}</button>
      <button class="btn sm ghost danger" data-perm="revoke" data-pkg="${esc(g.package)}" data-cap="${esc(g.capability)}">Revoke</button>
    </td>
  </tr>`).join("");
}
$("#permBody").addEventListener("click", async (e) => {
  const b = e.target.closest("button[data-perm]"); if (!b) return;
  const r = await window.hub.request("POST", `/v1/edge/permissions/${b.dataset.perm}`,
    { package: b.dataset.pkg, capability: b.dataset.cap });
  toast(r.json?.error ? r.json.error : `${b.dataset.perm} ${b.dataset.cap}`, !!r.json?.error);
  loadPerms();
});
$("#btnRefreshPerms").addEventListener("click", loadPerms);

// ---- Tools (app-registered webhooks) -----------------------------------------
async function loadTools() {
  const body = $("#toolsBody");
  const r = await window.hub.request("GET", "/v1/edge/tools");
  const tools = r.json?.tools || [];
  $("#toolsSummary").textContent = tools.length ? `${tools.length} registered` : "";
  if (!tools.length) {
    body.innerHTML = `<tr><td colspan="4">${emptyState("plug", "No tools registered",
      "Register a webhook above and the agent can call it — brokered through the firewall.")}</td></tr>`;
    return;
  }
  body.innerHTML = tools.map((t) => {
    let host = t.url; try { host = new URL(t.url).host; } catch (_) {}
    return `<tr>
      <td><strong>${esc(t.name)}</strong></td>
      <td class="mono">${esc(t.url)}</td>
      <td class="muted">${esc(t.description || "—")}</td>
      <td style="text-align:right;white-space:nowrap">
        <button class="btn sm ghost" data-allow-tool="${esc(t.url)}" title="Allow egress to ${esc(host)}">Allow egress</button>
        <button class="btn sm ghost danger" data-unreg="${esc(t.name)}">Remove</button>
      </td>
    </tr>`;
  }).join("");
}
$("#btnRegisterTool").addEventListener("click", async () => {
  const name = $("#toolName").value.trim();
  const url = $("#toolUrl").value.trim();
  const description = $("#toolDesc").value.trim();
  if (!name || !url) { toast("Name and URL are required", true); return; }
  const r = await window.hub.request("POST", "/v1/edge/tools/register", { name, url, description });
  if (r.json?.registered) {
    toast(`Registered ${r.json.registered}`);
    $("#toolName").value = $("#toolUrl").value = $("#toolDesc").value = "";
    loadTools();
  } else toast(r.json?.error || r.error || "register failed", true);
});
$("#toolsBody").addEventListener("click", async (e) => {
  const b = e.target.closest("button"); if (!b) return;
  if (b.dataset.unreg) {
    await window.hub.request("POST", "/v1/edge/tools/unregister", { name: b.dataset.unreg });
    toast(`Removed ${b.dataset.unreg}`); loadTools();
  } else if (b.dataset.allowTool) {
    const r = await window.hub.request("POST", "/v1/edge/egress/allow", { host: b.dataset.allowTool });
    toast(r.json?.host ? `Egress allowed for ${r.json.host}` : (r.json?.error || "failed"), !r.json?.host);
  }
});
$("#btnRefreshTools").addEventListener("click", loadTools);

// ---- Knowledge (embeddings + vector store + RAG) -----------------------------
async function loadCollections() {
  const el = $("#colsList");
  const r = await window.hub.request("POST", "/v1/edge/vectors/collections", {});
  const cols = r.json?.collections || [];
  if (r.json?.error) { el.className = "empty"; el.textContent = r.json.error; return; }
  if (!cols.length) { el.className = "empty"; el.textContent = "No collections yet — add documents to create one."; return; }
  el.className = "";
  el.innerHTML = cols.map((c) =>
    `<div class="row" style="margin-bottom:8px;justify-content:space-between">
      <span><span class="badge blue">${esc(c.name)}</span> <span class="muted">${c.count} doc${c.count === 1 ? "" : "s"}</span></span>
      <button class="btn sm ghost" data-usecol="${esc(c.name)}">Use</button>
    </div>`).join("");
}
$("#colsList").addEventListener("click", (e) => {
  const b = e.target.closest("button[data-usecol]"); if (!b) return;
  $("#kCol").value = b.dataset.usecol; $("#kQueryCol").value = b.dataset.usecol;
  toast(`Using '${b.dataset.usecol}'`);
});
$("#btnAddDocs").addEventListener("click", async () => {
  const collection = $("#kCol").value.trim() || "default";
  const lines = $("#kDocs").value.split("\n").map((s) => s.trim()).filter(Boolean);
  if (!lines.length) { toast("Enter some text first", true); return; }
  const btn = $("#btnAddDocs"); btn.disabled = true; btn.innerHTML = `<span class="spin"></span>`;
  const items = lines.map((text) => ({ text }));
  const r = await window.hub.request("POST", "/v1/edge/vectors/upsert", { collection, items });
  btn.disabled = false; btn.textContent = "Add & embed";
  if (r.json?.upserted != null) { toast(`Embedded ${r.json.upserted} doc(s) into '${collection}'`); $("#kDocs").value = ""; loadCollections(); }
  else toast(r.json?.error || r.error || "add failed", true);
});
$("#btnRag").addEventListener("click", () => runKnowledge("rag"));
$("#btnVecSearch").addEventListener("click", () => runKnowledge("search"));
$("#kQuery").addEventListener("keydown", (e) => { if (e.key === "Enter") runKnowledge("rag"); });

async function runKnowledge(kind) {
  const out = $("#kOutput");
  const collection = $("#kQueryCol").value.trim() || "default";
  const query = $("#kQuery").value.trim();
  const top_k = parseInt($("#kTopK").value, 10) || 4;
  if (!query) { toast("Enter a question", true); return; }
  out.innerHTML = `<span class="spin"></span> ${kind === "rag" ? "retrieving + answering" : "searching"}…`;
  if (kind === "rag") {
    const r = await window.hub.request("POST", "/v1/edge/rag", { collection, query, top_k });
    if (!r.json || r.json.error) { out.innerHTML = `<span class="refused">${esc(r.json?.error || r.error || "failed")}</span>`; return; }
    const sources = (r.json.sources || []).map((s) =>
      `<div class="muted">  • [${s.score.toFixed(3)}] ${esc(s.text)}</div>`).join("");
    out.innerHTML = `<div><strong>answer:</strong> ${esc(r.json.answer || "")}</div>` +
      (sources ? `\n<div class="step">sources:</div>${sources}` : "");
  } else {
    const r = await window.hub.request("POST", "/v1/edge/vectors/query", { collection, query, top_k });
    if (!r.json || r.json.error) { out.innerHTML = `<span class="refused">${esc(r.json?.error || r.error || "failed")}</span>`; return; }
    const matches = r.json.matches || [];
    out.innerHTML = matches.length
      ? matches.map((m, i) => `<div><span class="step">${i + 1}.</span> [${m.score.toFixed(3)}] ${esc(m.text)} <span class="muted mono">${esc(m.id)}</span></div>`).join("")
      : `<span class="empty">No matches in '${esc(collection)}'.</span>`;
  }
}

// ---- Benchmarks ---------------------------------------------------------------
// One fixed prompt, repeated, recorded per model. Fixed on purpose: tok/s varies with
// prompt length and content, so numbers gathered from whatever you happened to type are
// not comparable between models — which is the only thing a benchmark is for.
const BENCH_PROMPT = "Write one paragraph explaining why on-device AI matters for privacy.";
const BENCH_RUNS = 5;
let benchResults = [];
try { benchResults = JSON.parse(localStorage.getItem("edgelm.bench") || "[]"); } catch (_) {}
let benchSort = { key: "toks", dir: -1 };
let benching = false;

function saveBench() { try { localStorage.setItem("edgelm.bench", JSON.stringify(benchResults)); } catch (_) {} }

function renderBench() {
  const body = $("#benchBody");
  if (!benchResults.length) {
    body.innerHTML = `<tr><td colspan="5">${emptyState("spark", "No benchmarks yet",
      `Run ${BENCH_RUNS} generations against the active model to get a comparable number.`)}</td></tr>`;
    return;
  }
  const k = benchSort.key, d = benchSort.dir;
  const rows = [...benchResults].sort((a, b) =>
    (typeof a[k] === "string" ? String(a[k]).localeCompare(String(b[k])) : (a[k] - b[k])) * d);
  body.innerHTML = rows.map((r) => `<tr>
    <td><strong>${esc(r.model)}</strong></td>
    <td class="mono">${r.runs}</td>
    <td class="mono"><strong>${r.toks.toFixed(1)}</strong></td>
    <td class="mono">${Math.round(r.ttft)} ms</td>
    <td class="mono muted">${new Date(r.ts).toLocaleString()}</td>
  </tr>`).join("");
}

// Click a column header to sort. Delegated off the table so it survives re-renders.
$$("#tab-monitor th[data-sort]").forEach((th) =>
  th.addEventListener("click", () => {
    const key = th.dataset.sort;
    benchSort = { key, dir: benchSort.key === key ? -benchSort.dir : -1 };
    renderBench();
  }));

/** One streamed generation; resolves with { count, ms, ttft } or null on failure. */
function benchOnce() {
  return new Promise((resolve) => {
    const id = "b" + Date.now() + Math.random();
    const t0 = performance.now();
    let ttft = null, count = 0;
    window.hub.stream("/v1/chat/completions",
      { model: "default", stream: true, messages: [{ role: "user", content: BENCH_PROMPT }] }, id,
      { onToken: () => { if (ttft === null) ttft = performance.now() - t0; count++; },
        onEnd: () => resolve(count ? { count, ms: performance.now() - t0, ttft: ttft || 0 } : null),
        onError: () => resolve(null) });
  });
}

$("#btnBench").addEventListener("click", async () => {
  if (benching) return;
  const health = await window.hub.request("GET", "/health");
  const model = health.json?.warm?.[0] || health.json?.active || "active model";
  benching = true;
  $("#btnBench").disabled = true;
  const samples = [];
  for (let i = 1; i <= BENCH_RUNS; i++) {
    $("#benchStatus").textContent = `run ${i} of ${BENCH_RUNS}…`;
    const s = await benchOnce();
    if (!s) { $("#benchStatus").textContent = "failed — is a model installed and warm?"; break; }
    // Discard the first run: it includes model load / cold KV and would drag the average
    // down in a way that says nothing about steady-state throughput.
    if (i > 1) samples.push(s);
  }
  benching = false;
  $("#btnBench").disabled = false;
  if (samples.length) {
    const toks = avg(samples.map((s) => s.count / (s.ms / 1000)));
    const ttft = avg(samples.map((s) => s.ttft));
    benchResults = benchResults.filter((r) => r.model !== model);
    benchResults.push({ model, runs: samples.length, toks, ttft, ts: Date.now() });
    saveBench(); renderBench();
    $("#benchStatus").textContent = `${toks.toFixed(1)} tok/s over ${samples.length} runs (first discarded)`;
  }
});
$("#btnBenchClear").addEventListener("click", () => { benchResults = []; saveBench(); renderBench(); $("#benchStatus").textContent = ""; });

// ---- Logs (live adb logcat) ---------------------------------------------------
// The renderer keeps a capped ring of parsed lines and re-renders only what passes the
// current filter. Capped because logcat is unbounded — an all-day session would otherwise
// grow the DOM until the app crawls.
const LOG_MAX = 4000;
let logLines = [];          // { lvl, tag, msg, raw }
let logStreaming = false;
let logLevel = "all";
let logIdleTimer = null;

// `-v threadtime` format: "MM-DD HH:MM:SS.mmm  PID  TID L TAG: message"
const LOG_RE = /^\d{2}-\d{2}\s+[\d:.]+\s+\d+\s+\d+\s+([VDIWEF])\s+([^:]+?):\s?(.*)$/;

function parseLogLine(raw) {
  const m = LOG_RE.exec(raw);
  if (m) return { lvl: m[1], tag: m[2].trim(), msg: m[3], raw };
  return { lvl: raw.startsWith("!") ? "E" : "D", tag: "", msg: raw, raw };
}

function logPasses(l) {
  if (logLevel === "E" && !"EF".includes(l.lvl)) return false;
  if (logLevel === "W" && !"WEF".includes(l.lvl)) return false;
  const q = $("#logFilter").value.trim().toLowerCase();
  if (q && !l.raw.toLowerCase().includes(q)) return false;
  return true;
}

function renderLogs() {
  const view = $("#logView");
  const shown = logLines.filter(logPasses);
  $("#logCount").textContent = shown.length
    ? `${shown.length}${shown.length !== logLines.length ? ` / ${logLines.length}` : ""} lines`
    : "";
  if (!shown.length) {
    view.innerHTML = logStreaming
      ? emptyState("spark", "Nothing matches", "Streaming, but no line passes the current filter. Try All, or clear the text filter.")
      : emptyState("spark", "Not streaming", "Press Start to attach to adb logcat. Requires adb on your PATH and a connected device.");
    return;
  }
  view.innerHTML = shown.map((l) =>
    `<div class="logline ${l.lvl}${l.mark ? " mark" : ""}"><span class="lv">${l.lvl}</span>` +
    `<span class="tg">${esc(l.tag)}</span><span class="ms">${esc(l.msg)}</span></div>`).join("");
  if ($("#logFollow").checked) view.scrollTop = view.scrollHeight;
}

function appendLogs(raws) {
  // Mark the first line of a burst that follows a quiet gap — makes it obvious which lines
  // your last action produced, which is the whole reason you're staring at a log.
  const first = logLines.length > 0 && logIdleTimer === null;
  raws.forEach((r, i) => {
    if (!r.trim()) return;
    const l = parseLogLine(r);
    if (i === 0 && first) l.mark = true;
    logLines.push(l);
  });
  if (logLines.length > LOG_MAX) logLines = logLines.slice(-LOG_MAX);
  clearTimeout(logIdleTimer);
  logIdleTimer = setTimeout(() => { logIdleTimer = null; }, 1500);
  renderLogs();
}

function setLogStreaming(on) {
  logStreaming = on;
  const b = $("#btnLogToggle");
  b.textContent = on ? "■ Stop" : "▶ Start";
  b.classList.toggle("danger-o", on);
}

$("#btnLogToggle").addEventListener("click", async () => {
  if (logStreaming) { await window.hub.logStop(); setLogStreaming(false); renderLogs(); return; }
  setLogStreaming(true);
  const r = await window.hub.logStart({}, {
    onLine: appendLogs,
    onEnd: (err) => { setLogStreaming(false); renderLogs(); if (err) toast(err, true); },
  });
  if (!r.ok) { setLogStreaming(false); toast(r.error || "could not start logcat", true); }
  renderLogs();
});
$("#btnLogClear").addEventListener("click", () => { logLines = []; renderLogs(); });
$("#logFilter").addEventListener("input", renderLogs);
$$("#logLevelSeg .seg-btn").forEach((b) => b.addEventListener("click", () => {
  $$("#logLevelSeg .seg-btn").forEach((x) => x.classList.remove("active"));
  b.classList.add("active");
  logLevel = b.dataset.lvl;
  renderLogs();
}));

// ---- Theme (light / dark) -----------------------------------------------------
const SUN = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/></svg>`;
const MOON = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linejoin="round"><path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8Z"/></svg>`;
function applyTheme(t) {
  document.documentElement.dataset.theme = t;
  $("#btnTheme").innerHTML = t === "light" ? MOON : SUN;
  // The native minimise/maximise/close are painted by the OS, so they have to be told about
  // the theme separately — otherwise light mode leaves pale controls invisible on pale chrome.
  window.hub.setTitleBarTheme?.(t);
  if ($("#tab-monitor").classList.contains("active")) drawChart();
}
$("#btnTheme").addEventListener("click", () => {
  const next = document.documentElement.dataset.theme === "light" ? "dark" : "light";
  try { localStorage.setItem("edgelm.theme", next); } catch (_) {}
  applyTheme(next);
});
applyTheme((() => { try { return localStorage.getItem("edgelm.theme") || "dark"; } catch (_) { return "dark"; } })());

// ---- Top bar controls ---------------------------------------------------------
$("#btnReconnect").addEventListener("click", async () => { await applyTarget(); await bootstrap(); });
$("#btnForward").addEventListener("click", async () => {
  await applyTarget();
  const dev = await window.hub.adbDevices();
  const fwd = await window.hub.adbForward();
  if (fwd.ok) { toast("adb forward set"); setTimeout(bootstrap, 400); }
  else toast(fwd.error || "adb not found — is it on your PATH?", true);
});

// ---- Boot ---------------------------------------------------------------------
async function bootstrap() {
  await applyTarget();
  await checkHealth();
  // Reopen wherever the user left off — a console you reopen twenty times a day shouldn't
  // reset to Models every time.
  const saved = (() => { try { return localStorage.getItem("edgelm.tab"); } catch (_) { return null; } })();
  showTab(TAB_ORDER.includes(saved) ? saved : "models");
  setupPoll();
  startDownloadPoll();   // app-wide, so the topbar indicator works from any tab
  // Sync the Playground to its default mode. Runs here, not at definition time, because the
  // handler touches chatLog — which is declared further down the file.
  modeSel.dispatchEvent(new Event("change"));
}
bootstrap();
