// Tauri-backed desktop interface. Escape network-supplied names via textContent.
const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;
const $ = (id) => document.getElementById(id);
const portOf = (field) => { const p = Number($(field).value); if (!Number.isInteger(p) || p < 1 || p > 65535) throw Error('Port must be between 1 and 65535'); return p; };
let lanAddrs = [];
let serverBusy = false;
let clientBusy = false;
let clientRequested = false;

function selectTab(which) {
  const host = which === 'server';
  for (const [key, visible] of [['server', host], ['client', !host]]) {
    $(`tab-${key}`).classList.toggle('active', visible);
    $(`tab-${key}`).setAttribute('aria-selected', String(visible));
    $(`pane-${key}`).classList.toggle('active', visible);
    $(`pane-${key}`).hidden = !visible;
  }
}
$('tab-server').onclick = () => selectTab('server');
$('tab-client').onclick = () => selectTab('client');

function fmtBytes(n) {
  if (n === undefined || n === null) return '—';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let num = Number(n), i = 0;
  while (num >= 1024 && i < units.length - 1) { num /= 1024; i++; }
  return `${num.toFixed(i === 0 || num >= 100 ? 0 : 1)} ${units[i]}`;
}
function cell(row, value) {
  const td = document.createElement('td');
  td.textContent = String(value);
  row.appendChild(td);
  return td;
}
function message(id, value) {
  $(id).textContent = value || '';
  $(id).hidden = !value;
}

async function loadAddresses() {
  try {
    lanAddrs = await invoke('lan_address_list');
    const sel = $('srv-host');
    sel.replaceChildren(new Option('All interfaces · recommended', '0.0.0.0'));
    for (const a of lanAddrs) sel.add(new Option(a, a));
    // Bind on all interfaces so Wi-Fi and Ethernet devices can both connect.
    sel.value = '0.0.0.0';
  } catch (e) { message('srv-error', `Could not list network interfaces: ${e}`); }
}
async function loadDevices() {
  try {
    const devices = await invoke('list_capture_devices');
    const sel = $('srv-device');
    sel.replaceChildren(new Option('System default', ''));
    for (const d of devices) sel.add(new Option(`${d.is_default ? '● ' : ''}${d.name}`, d.name));
  } catch (e) { message('srv-error', `Could not list capture devices: ${e}`); }
  try {
    const devices = await invoke('list_output_devices_cmd');
    const sel = $('cli-device');
    sel.replaceChildren(new Option('System default', ''));
    for (const d of devices) sel.add(new Option(`${d.is_default ? '● ' : ''}${d.name}`, d.name));
  } catch (e) { $('cl-msg').textContent = `Could not list output devices: ${e}`; }
}
$('srv-block').oninput = (e) => $('srv-block-label').textContent = `${e.target.value} ms`;
$('cli-buffer').oninput = (e) => $('cli-buffer-label').textContent = `${e.target.value} ms`;
$('cli-volume').oninput = (e) => $('cli-volume-label').textContent = `${e.target.value}%`;

$('srv-start').onclick = async () => {
  if (serverBusy) return;
  serverBusy = true;
  $('srv-start').disabled = true;
  message('srv-error', '');
  try {
    await invoke('server_start', { opts: {
      host: $('srv-host').value === '0.0.0.0' ? null : $('srv-host').value,
      port: portOf('srv-port'), source: $('srv-source').value,
      device: $('srv-device').value || null, encoding: $('srv-encoding').value,
      block_ms: Number($('srv-block').value), name: $('srv-name').value.trim() || 'AudioShare-RS',
      mdns: $('srv-mdns').checked,
    }});
  } catch (e) { message('srv-error', `Unable to share audio: ${e}`); }
  finally { serverBusy = false; await refreshStats(); }
};
$('srv-stop').onclick = async () => {
  $('srv-stop').disabled = true;
  try { await invoke('server_stop'); }
  catch (e) { message('srv-error', `Unable to stop sharing: ${e}`); }
  await refreshStats();
};

$('scan-btn').onclick = async () => {
  $('scan-btn').disabled = true;
  $('scan-status').textContent = 'Searching for Audio Share hosts…';
  try {
    const found = await invoke('discover_servers', { timeoutMs: 3500 });
    const rows = $('mdns-rows'); rows.replaceChildren();
    $('mdns-table').hidden = found.length === 0;
    for (const d of found) {
      const tr = document.createElement('tr');
      cell(tr, d.name); cell(tr, `${d.host}:${d.port}`);
      const last = document.createElement('td');
      const select = document.createElement('button');
      select.className = 'btn secondary'; select.textContent = 'Select';
      select.onclick = () => { $('cli-host').value = d.host; $('cli-port').value = d.port; $('cli-host').focus(); };
      last.appendChild(select); tr.appendChild(last); rows.appendChild(tr);
    }
    $('scan-status').textContent = found.length ? `${found.length} host${found.length === 1 ? '' : 's'} available` : 'No hosts found. You can enter an IP address manually.';
  } catch (e) { $('scan-status').textContent = `Discovery failed: ${e}`; }
  finally { $('scan-btn').disabled = false; }
};

$('cli-start').onclick = async () => {
  if (clientBusy || clientRequested) return;
  clientBusy = true;
  $('cli-start').disabled = true;
  try {
    const host = $('cli-host').value.trim();
    if (!host) throw Error('Enter a host address or select a discovered device');
    await invoke('client_start', { opts: {
      host, port: portOf('cli-port'), tcp_data: $('cli-tcp').checked,
      output_device: $('cli-device').value || null,
      buffer_ms: Number($('cli-buffer').value), volume: Number($('cli-volume').value) / 100,
    }});
    clientRequested = true;
    $('cl-msg').textContent = `Connecting to ${host}…`;
  } catch (e) { $('cl-msg').textContent = `Could not start playback: ${e}`; }
  finally { clientBusy = false; await refreshStats(); }
};
$('cli-stop').onclick = async () => {
  $('cli-stop').disabled = true;
  try {
    await invoke('client_stop');
    clientRequested = false;
    $('cl-msg').textContent = 'Disconnected';
  } catch (e) { $('cl-msg').textContent = `Could not disconnect: ${e}`; }
  await refreshStats();
};

function renderStats({ server, client }) {
  $('st-clients').textContent = server.running ? server.clients.length : '0';
  $('st-bytes').textContent = fmtBytes(server.running ? server.total_bytes : 0);
  $('st-format').textContent = server.running ? server.format : '—';
  $('st-drops').textContent = server.running ? server.udp_drops : '0';
  $('host-state-title').textContent = server.running ? 'Your audio is live' : 'Ready when you are';
  $('peer-table').hidden = !server.running || server.clients.length === 0;
  $('peer-empty').hidden = server.running && server.clients.length > 0;
  const peerRows = $('peer-rows'); peerRows.replaceChildren();
  if (server.running) {
    for (const p of server.clients) {
      const tr = document.createElement('tr');
      cell(tr, p.addr); cell(tr, p.tcp_data ? 'TCP' : 'UDP');
      cell(tr, p.rtt_ms == null ? '—' : `${p.rtt_ms} ms`); cell(tr, fmtBytes(p.sent_bytes));
      peerRows.appendChild(tr);
    }
    // Avoid advertising a wildcard bind address to users.
    const addr = (server.bind_addr.startsWith('0.0.0.0') || server.bind_addr.startsWith('[::]'))
      ? (lanAddrs.find((a) => /^(10\.|172\.(1[6-9]|2\d|3[01])\.|192\.168\.)/.test(a)) || lanAddrs[0])
      : server.bind_addr.split(':')[0];
    $('connect-hint').textContent = addr ? `Connect from a phone at ${addr}:${server.port}` : `Sharing on port ${server.port}. Find your computer's LAN IP to connect.`;
  } else $('connect-hint').textContent = 'Start sharing to make your audio available.';
  $('srv-start').disabled = server.running || serverBusy;
  $('srv-stop').disabled = !server.running;

  $('cl-buffer').textContent = client.connected ? `${client.buffered_ms} ms` : '—';
  $('cl-recv').textContent = fmtBytes(client.bytes_received);
  $('cl-loss').textContent = client.lost_packets;
  $('cl-rtt').textContent = client.rtt_ms == null ? '—' : `${client.rtt_ms} ms`;
  $('client-state-title').textContent = client.connected ? 'Now playing' : clientRequested ? 'Trying to connect' : 'Not connected';
  $('cli-start').disabled = clientRequested || clientBusy;
  // A reconnecting client MUST remain stoppable.
  $('cli-stop').disabled = !clientRequested;
  if (client.connected) $('cl-msg').textContent = `Playing from ${client.server_name} · ${client.format}`;
  else if (clientRequested) $('cl-msg').textContent = client.last_error ? `Reconnecting: ${client.last_error}` : 'Connecting…';

  const status = $('conn-pill');
  if (client.connected) { status.className = 'pill ok'; status.textContent = 'Listening'; $('subtitle').textContent = `Playing ${client.server_name}`; }
  else if (server.running) { status.className = 'pill ok'; status.textContent = `${server.clients.length} listening`; $('subtitle').textContent = 'Sharing on your local network'; }
  else if (clientRequested) { status.className = 'pill'; status.textContent = 'Connecting'; $('subtitle').textContent = 'Trying to reach host'; }
  else { status.className = 'pill'; status.textContent = 'Idle'; $('subtitle').textContent = 'Ready to share'; }
}

async function refreshStats() {
  try {
    const [server, client] = await Promise.all([invoke('server_stats'), invoke('client_stats')]);
    renderStats({ server, client });
  } catch (e) { console.warn('Status refresh failed', e); }
}
listen('tick', (ev) => renderStats(ev.payload)).catch(console.warn);
loadAddresses();
loadDevices();
refreshStats();
