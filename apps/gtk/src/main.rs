//! Native GTK4 frontend. All audio/network work stays on an independent
//! tokio worker; the GTK main loop only reads small status snapshots.
use std::net::{IpAddr, Ipv4Addr};
use std::sync::{mpsc, Arc, Mutex};
use std::time::Duration;

use ash_core::capture::SourceSelection;
use ash_core::client::sink::CpalSinkFactory;
use ash_core::client::{discover_servers, run_client, ClientConfig, ClientHandle};
use ash_core::protocol::Encoding;
use ash_core::server::{ServerConfig, ServerHandle};
use gtk4 as gtk;
use gtk::glib;
use gtk::prelude::*;

#[derive(Clone)]
struct View {
    server: String,
    client: String,
    clients: String,
    streamed: String,
    received: String,
    discovered: Vec<(String, String, u16)>,
    scan_epoch: u64,
}
impl Default for View {
    fn default() -> Self {
        Self {
            server: "Not sharing".into(),
            client: "Not listening".into(),
            clients: "0 listeners".into(),
            streamed: "0 bytes streamed".into(),
            received: "0 bytes received".into(),
            discovered: Vec::new(),
            scan_epoch: 0,
        }
    }
}

enum Command {
    Serve { port: u16, source: String, name: String },
    StopServer,
    Play { host: String, port: u16, tcp: bool, buffer_ms: u32 },
    StopClient,
    Scan,
}

fn spawn_engine(rx: mpsc::Receiver<Command>, model: Arc<Mutex<View>>) {
    std::thread::spawn(move || {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("Tokio runtime");
        runtime.block_on(async move {
            let mut server: Option<ServerHandle> = None;
            let mut client: Option<ClientHandle> = None;
            let mut server_error = String::new();
            let mut client_error = String::new();
            loop {
                loop {
                    match rx.try_recv() {
                        Ok(Command::Serve { port, source, name }) => {
                            if let Some(mut s) = server.take() { s.stop().await; }
                            let source = match source.as_str() {
                                "test" => SourceSelection::Sine { sample_rate: 48000, channels: 2 },
                                "mic" => SourceSelection::Input { device: None },
                                _ => SourceSelection::Loopback { device: None },
                            };
                            let config = ServerConfig {
                                host: IpAddr::V4(Ipv4Addr::UNSPECIFIED), port, source,
                                encoding: Encoding::S16Le, block_ms: 20,
                                name, mdns: true,
                            };
                            match ServerHandle::start(config).await {
                                Ok(s) => { server = Some(s); server_error.clear(); }
                                Err(e) => server_error = format!("Could not start sharing: {e:#}"),
                            }
                        }
                        Ok(Command::StopServer) => {
                            if let Some(mut s) = server.take() { s.stop().await; }
                            server_error.clear();
                        }
                        Ok(Command::Play { host, port, tcp, buffer_ms }) => {
                            if let Some(mut c) = client.take() { c.stop().await; }
                            let cfg = ClientConfig {
                                host, port, tcp_data: tcp, retry: true,
                                sink_factory: Some(Box::new(CpalSinkFactory {
                                    device: None, volume: 1.0, buffer_ms,
                                })),
                            };
                            match run_client(cfg).await {
                                Ok(c) => { client = Some(c); client_error.clear(); }
                                Err(e) => client_error = format!("Could not start listening: {e:#}"),
                            }
                        }
                        Ok(Command::StopClient) => {
                            if let Some(mut c) = client.take() { c.stop().await; }
                            client_error.clear();
                        }
                        Ok(Command::Scan) => {
                            let discovered = discover_servers(Duration::from_secs(3));
                            let mut state = model.lock().expect("state");
                            state.scan_epoch += 1;
                            match discovered {
                                Ok(servers) => {
                                    state.discovered = servers.into_iter().map(|s| (s.name, s.host, s.port)).collect();
                                    if state.discovered.is_empty() { client_error = "No hosts found; enter the IP manually".into(); }
                                }
                                Err(e) => client_error = format!("Discovery failed: {e:#}"),
                            }
                        }
                        Err(mpsc::TryRecvError::Empty) => break,
                        Err(mpsc::TryRecvError::Disconnected) => {
                            if let Some(mut c) = client.take() { c.stop().await; }
                            if let Some(mut s) = server.take() { s.stop().await; }
                            return;
                        }
                    }
                }
                {
                    let mut state = model.lock().expect("state");
                    if let Some(s) = &server {
                        let stats = s.stats();
                        state.server = format!("Sharing on port {} · {}", stats.port, stats.format);
                        state.clients = format!("{} listeners", stats.clients.len());
                        state.streamed = format!("{} bytes streamed", stats.total_bytes);
                    } else {
                        state.server = if server_error.is_empty() { "Not sharing".into() } else { server_error.clone() };
                        state.clients = "0 listeners".into();
                        state.streamed = "0 bytes streamed".into();
                    }
                    if let Some(c) = &client {
                        let stats = c.stats();
                        state.client = if stats.connected {
                            format!("Playing {}", stats.server_name)
                        } else if let Some(error) = &stats.last_error {
                            format!("Reconnecting: {error}")
                        } else { "Connecting…".into() };
                        state.received = format!("{} bytes received · {} lost packets", stats.bytes_received, stats.lost_packets);
                    } else {
                        state.client = if client_error.is_empty() { "Not listening".into() } else { client_error.clone() };
                        state.received = "0 bytes received".into();
                    }
                }
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
        });
    });
}

fn field(label: &str, widget: &impl IsA<gtk::Widget>, grid: &gtk::Grid, row: i32) {
    let text = gtk::Label::new(Some(label));
    text.set_halign(gtk::Align::Start);
    grid.attach(&text, 0, row, 1, 1);
    grid.attach(widget, 1, row, 1, 1);
}
fn panel(title: &str) -> (gtk::Box, gtk::Frame) {
    let v = gtk::Box::new(gtk::Orientation::Vertical, 14);
    v.set_margin_top(14);
    v.set_margin_bottom(16);
    let frame = gtk::Frame::new(Some(title));
    frame.add_css_class("settings-frame");
    v.append(&frame);
    (v, frame)
}

fn build_ui(app: &gtk::Application, tx: mpsc::Sender<Command>, model: Arc<Mutex<View>>) {
    let window = gtk::ApplicationWindow::builder()
        .application(app).title("Audio Share").default_width(740).default_height(570).build();
    let body = gtk::Box::new(gtk::Orientation::Vertical, 0);
    let header = gtk::HeaderBar::new();
    let heading = gtk::Label::new(Some("Audio Share"));
    heading.add_css_class("title-2");
    header.set_title_widget(Some(&heading));
    window.set_titlebar(Some(&header));

    let stack = gtk::Stack::new();
    stack.set_transition_type(gtk::StackTransitionType::SlideLeftRight);
    let tabs = gtk::StackSwitcher::new();
    tabs.set_stack(Some(&stack));
    tabs.set_halign(gtk::Align::Center);
    tabs.set_margin_top(14);
    tabs.set_margin_bottom(12);
    body.append(&tabs);
    body.append(&stack);

    let (host_page, host_frame) = panel("Share this computer");
    host_page.set_margin_start(22);
    host_page.set_margin_end(22);
    let host_content = gtk::Box::new(gtk::Orientation::Vertical, 14);
    host_content.set_margin_top(16); host_content.set_margin_bottom(16);
    host_content.set_margin_start(16); host_content.set_margin_end(16);
    let host_grid = gtk::Grid::new();
    host_grid.set_row_spacing(12); host_grid.set_column_spacing(18);
    let host_name = gtk::Entry::new();
    host_name.set_text("AudioShare-RS");
    field("Display name", &host_name, &host_grid, 0);
    let host_port = gtk::SpinButton::with_range(1.0, 65535.0, 1.0);
    host_port.set_value(65530.0);
    field("TCP / UDP port", &host_port, &host_grid, 1);
    let source = gtk::ComboBoxText::new();
    source.append(Some("loopback"), "System audio");
    source.append(Some("mic"), "Microphone");
    source.append(Some("test"), "Test tone");
    source.set_active_id(Some("loopback"));
    field("Capture source", &source, &host_grid, 2);
    host_content.append(&host_grid);
    let host_buttons = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    let start = gtk::Button::with_label("Start sharing"); start.add_css_class("suggested-action");
    let stop = gtk::Button::with_label("Stop sharing");
    host_buttons.append(&start); host_buttons.append(&stop);
    host_content.append(&host_buttons);
    let status = gtk::Label::new(Some("Not sharing")); status.set_wrap(true); status.set_xalign(0.0);
    status.add_css_class("title-3");
    host_content.append(&status);
    let host_numbers = gtk::Label::new(Some("0 listeners")); host_numbers.set_xalign(0.0);
    host_content.append(&host_numbers);
    host_frame.set_child(Some(&host_content));
    stack.add_titled(&host_page, Some("share"), "Share audio");
    {
        let tx = tx.clone();
        start.connect_clicked(move |_| {
            let _ = tx.send(Command::Serve {
                port: host_port.value_as_int() as u16,
                source: source.active_id().map(|s| s.to_string()).unwrap_or_else(|| "loopback".into()),
                name: host_name.text().to_string(),
            });
        });
    }
    {
        let tx = tx.clone();
        stop.connect_clicked(move |_| { let _ = tx.send(Command::StopServer); });
    }

    let (client_page, client_frame) = panel("Listen to another computer");
    client_page.set_margin_start(22); client_page.set_margin_end(22);
    let client_content = gtk::Box::new(gtk::Orientation::Vertical, 14);
    client_content.set_margin_top(16); client_content.set_margin_bottom(16);
    client_content.set_margin_start(16); client_content.set_margin_end(16);
    let client_grid = gtk::Grid::new();
    client_grid.set_row_spacing(12); client_grid.set_column_spacing(18);
    let host = gtk::Entry::new(); host.set_placeholder_text(Some("192.168.1.10"));
    field("Host address", &host, &client_grid, 0);
    let port = gtk::SpinButton::with_range(1.0, 65535.0, 1.0);
    port.set_value(65530.0);
    field("Port", &port, &client_grid, 1);
    let buffer = gtk::SpinButton::with_range(40.0, 400.0, 10.0);
    buffer.set_value(120.0);
    field("Buffer (ms)", &buffer, &client_grid, 2);
    let tcp = gtk::CheckButton::with_label("TCP fallback (for blocked UDP)");
    client_content.append(&client_grid); client_content.append(&tcp);
    let client_buttons = gtk::Box::new(gtk::Orientation::Horizontal, 10);
    let play = gtk::Button::with_label("Connect & listen"); play.add_css_class("suggested-action");
    let disconnect = gtk::Button::with_label("Disconnect");
    let scan = gtk::Button::with_label("Scan network");
    client_buttons.append(&play); client_buttons.append(&disconnect); client_buttons.append(&scan);
    client_content.append(&client_buttons);
    let discovered = gtk::ComboBoxText::new();
    discovered.append_text("Select a discovered host…");
    discovered.set_active(Some(0));
    client_content.append(&discovered);
    let client_status = gtk::Label::new(Some("Not listening"));
    client_status.set_wrap(true); client_status.set_xalign(0.0);
    client_status.add_css_class("title-3"); client_content.append(&client_status);
    let client_numbers = gtk::Label::new(Some("0 bytes received"));
    client_numbers.set_xalign(0.0); client_content.append(&client_numbers);
    client_frame.set_child(Some(&client_content));
    stack.add_titled(&client_page, Some("listen"), "Listen");
    {
        let tx = tx.clone();
        let host = host.clone();
        play.connect_clicked(move |_| {
            let _ = tx.send(Command::Play {
                host: host.text().to_string().trim().to_string(),
                port: port.value_as_int() as u16,
                tcp: tcp.is_active(),
                buffer_ms: buffer.value_as_int() as u32,
            });
        });
    }
    {
        let tx = tx.clone();
        disconnect.connect_clicked(move |_| { let _ = tx.send(Command::StopClient); });
    }
    {
        let tx = tx.clone();
        scan.connect_clicked(move |_| { let _ = tx.send(Command::Scan); });
    }
    let selected = Arc::clone(&model);
    let host_for_choice = host.clone();
    discovered.connect_changed(move |combo| {
        if let Some(index) = combo.active() {
            if index == 0 { return; }
            if let Some((_, addr, _)) = selected.lock().expect("state").discovered.get(index as usize - 1) {
                host_for_choice.set_text(addr);
            }
        }
    });

    let mut previous_scan = 0;
    glib::timeout_add_local(Duration::from_millis(350), move || {
        let snapshot = model.lock().expect("state").clone();
        status.set_text(&snapshot.server);
        host_numbers.set_text(&format!("{} · {}", snapshot.clients, snapshot.streamed));
        client_status.set_text(&snapshot.client);
        client_numbers.set_text(&snapshot.received);
        if snapshot.scan_epoch != previous_scan {
            previous_scan = snapshot.scan_epoch;
            discovered.remove_all();
            discovered.append_text("Select a discovered host…");
            for (name, addr, port) in &snapshot.discovered {
                discovered.append_text(&format!("{name} · {addr}:{port}"));
            }
            discovered.set_active(Some(0));
        }
        glib::ControlFlow::Continue
    });
    window.set_child(Some(&body));
    window.present();
}

fn main() {
    let model = Arc::new(Mutex::new(View::default()));
    let (tx, rx) = mpsc::channel();
    spawn_engine(rx, Arc::clone(&model));
    let app = gtk::Application::builder().application_id("io.audiosharers.Gtk").build();
    app.connect_activate(move |app| build_ui(app, tx.clone(), Arc::clone(&model)));
    app.run();
}
