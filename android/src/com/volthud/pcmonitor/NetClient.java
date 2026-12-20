package com.volthud.pcmonitor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

public final class NetClient {
    public static final int DEFAULT_PORT = 8765;
    public static final int DISCOVER_PORT = 8766;

    public interface Listener {
        void onConnectionChanged(boolean connected, String status);
        void onHostDiscovered(String name, String ip, int port);
    }

    private final TelemetryState state;
    private final Listener listener;
    private final LinkedBlockingQueue<String> outQueue = new LinkedBlockingQueue<>(32);

    private volatile boolean running = false;
    private volatile String host = "";
    private volatile int port = DEFAULT_PORT;
    private volatile boolean reconnectRequested = false;
    private volatile Socket currentSocket = null;
    private Thread netThread;
    private Thread discoverThread;
    private Thread probeThread;
    private Thread txThread;

    public NetClient(TelemetryState state, Listener listener) {
        this.state = state;
        this.listener = listener;
    }

    public void start(String initialHost, int initialPort) {
        if (running) return;
        this.host = initialHost == null ? "" : initialHost.trim();
        this.port = initialPort > 0 ? initialPort : DEFAULT_PORT;
        state.targetHost = this.host;
        state.targetPort = this.port;
        running = true;

        discoverThread = new Thread(this::discoveryListenLoop, "volthud-discover");
        discoverThread.setDaemon(true);
        discoverThread.start();

        probeThread = new Thread(this::discoveryProbeLoop, "volthud-probe");
        probeThread.setDaemon(true);
        probeThread.start();

        txThread = new Thread(this::txLoop, "volthud-tx");
        txThread.setDaemon(true);
        txThread.start();

        netThread = new Thread(this::tcpLoop, "volthud-tcp");
        netThread.setDaemon(true);
        netThread.start();
    }

    public void stop() {
        running = false;
        closeSocket();
        if (discoverThread != null) discoverThread.interrupt();
        if (probeThread != null) probeThread.interrupt();
        if (txThread != null) txThread.interrupt();
        if (netThread != null) netThread.interrupt();
    }

    public void connectTo(String newHost, int newPort) {
        this.host = newHost == null ? "" : newHost.trim();
        this.port = newPort > 0 ? newPort : DEFAULT_PORT;
        state.targetHost = this.host;
        state.targetPort = this.port;
        reconnectRequested = true;
        closeSocket();
    }

    public void sendVolumeSet(int value) {
        int clamped = Math.max(0, Math.min(150, value));
        state.localVolValue = clamped;
        state.localVolOverrideUntil = System.currentTimeMillis() + 650L;
        synchronized (state) {
            state.volume = clamped;
        }
        enqueue("{\"cmd\":\"vol_set\",\"value\":" + clamped + "}\n");
    }

    public void sendVolumeDelta(int delta) {
        int next;
        synchronized (state) {
            next = Math.max(0, Math.min(150, state.volume + delta));
            state.volume = next;
        }
        state.localVolValue = next;
        state.localVolOverrideUntil = System.currentTimeMillis() + 650L;
        enqueue("{\"cmd\":\"vol_delta\",\"value\":" + delta + "}\n");
    }

    public void sendMuteToggle() {
        synchronized (state) {
            state.muted = !state.muted;
        }
        enqueue("{\"cmd\":\"mute_toggle\"}\n");
    }

    public void triggerProbeNow() {
        new Thread(this::sendProbePacket, "volthud-probe-once").start();
    }

    private void enqueue(String jsonLine) {
        if (!outQueue.offer(jsonLine)) {
            outQueue.poll();
            outQueue.offer(jsonLine);
        }
    }

    private void closeSocket() {
        Socket s = currentSocket;
        currentSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void sendProbePacket() {
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            byte[] payload = "VOLTHUD_DISCOVER".getBytes(StandardCharsets.UTF_8);
            DatagramPacket pkt = new DatagramPacket(
                payload, payload.length,
                InetAddress.getByName("255.255.255.255"),
                DISCOVER_PORT
            );
            ds.send(pkt);
        } catch (IOException ignored) {
        }
    }

    private void discoveryProbeLoop() {
        while (running) {
            if (!state.connected) {
                sendProbePacket();
            }
            try {
                Thread.sleep(state.connected ? 6000L : 1800L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void discoveryListenLoop() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(DISCOVER_PORT));
            sock.setSoTimeout(1500);
            byte[] buf = new byte[1024];
            while (running) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    JSONObject obj = new JSONObject(text);
                    if (!"volthud".equals(obj.optString("type"))) continue;
                    String name = obj.optString("name", "PC");
                    String ip = obj.optString("ip", pkt.getAddress().getHostAddress());
                    if (ip.isEmpty() || "127.0.0.1".equals(ip)) {
                        ip = pkt.getAddress().getHostAddress();
                    }
                    int p = obj.optInt("port", DEFAULT_PORT);
                    state.upsertDiscovered(name, ip, p);
                    if (listener != null) listener.onHostDiscovered(name, ip, p);
                    // Auto-connect if no host configured yet
                    if (host.isEmpty() && !state.connected) {
                        connectTo(ip, p);
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (sock != null) sock.close();
        }
    }

    private void txLoop() {
        long lastPing = 0L;
        while (running) {
            try {
                String msg = outQueue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS);
                Socket s = currentSocket;
                if (s == null || s.isClosed() || !s.isConnected()) {
                    continue;
                }
                OutputStream os = s.getOutputStream();
                if (msg != null) {
                    os.write(msg.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                long now = System.currentTimeMillis();
                if (now - lastPing >= 2500L) {
                    lastPing = now;
                    String ping = "{\"cmd\":\"ping\",\"t\":" + now + "}\n";
                    os.write(ping.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } catch (InterruptedException e) {
                return;
            } catch (IOException ignored) {
                closeSocket();
            }
        }
    }

    private void tcpLoop() {
        int packetCount = 0;
        long rateWindowStart = System.currentTimeMillis();

        while (running) {
            reconnectRequested = false;
            String target = host;
            int targetPort = port;

            if (target == null || target.isEmpty()) {
                state.connected = false;
                state.statusText = "SCANNING";
                if (listener != null) listener.onConnectionChanged(false, "SCANNING");
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException e) {
                    return;
                }
                continue;
            }

            Socket sock = null;
            try {
                state.statusText = "CONNECTING";
                if (listener != null) listener.onConnectionChanged(false, "CONNECTING");
                sock = new Socket();
                sock.connect(new InetSocketAddress(target, targetPort), 2500);
                sock.setTcpNoDelay(true);
                sock.setSoTimeout(3500);
                currentSocket = sock;

                state.connected = true;
                state.hasEverConnected = true;
                state.statusText = "LIVE";
                if (listener != null) listener.onConnectionChanged(true, "LIVE");

                BufferedReader reader = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8), 8192
                );
                packetCount = 0;
                rateWindowStart = System.currentTimeMillis();

                String line;
                while (running && !reconnectRequested && (line = reader.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    parsePacket(line);
                    packetCount++;
                    long now = System.currentTimeMillis();
                    state.lastPacketMs = now;
                    if (now - rateWindowStart >= 1000L) {
                        state.streamHz = packetCount * 1000f / (now - rateWindowStart);
                        packetCount = 0;
                        rateWindowStart = now;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                closeSocket();
                if (sock != null) {
                    try {
                        sock.close();
                    } catch (IOException ignored) {
                    }
                }
                state.connected = false;
                state.streamHz = 0f;
                state.clearAudio();
                state.statusText = host.isEmpty() ? "SCANNING" : "OFFLINE";
                if (listener != null) listener.onConnectionChanged(false, state.statusText);
            }

            if (!running) break;
            if (!reconnectRequested) {
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private void parsePacket(String line) {
        try {
            JSONObject root = new JSONObject(line);
            String type = root.optString("type");
            if ("pong".equals(type)) {
                long sent = root.optLong("t", 0L);
                if (sent > 0L) {
                    state.latencyMs = (int) Math.max(0L, System.currentTimeMillis() - sent);
                }
                return;
            }
            if (!"frame".equals(type)) return;

            synchronized (state) {
                JSONObject audio = root.optJSONObject("audio");
                if (audio != null) {
                    if (System.currentTimeMillis() > state.localVolOverrideUntil) {
                        state.volume = audio.optInt("volume", state.volume);
                    }
                    state.muted = audio.optBoolean("muted", false);
                    state.sinkName = audio.optString("sink", state.sinkName);
                    state.rms = (float) audio.optDouble("rms", 0.0);
                    state.rmsL = (float) audio.optDouble("rms_l", 0.0);
                    state.rmsR = (float) audio.optDouble("rms_r", 0.0);
                    state.peak = (float) audio.optDouble("peak", 0.0);
                    state.peakL = (float) audio.optDouble("peak_l", 0.0);
                    state.peakR = (float) audio.optDouble("peak_r", 0.0);
                    state.db = (float) audio.optDouble("db", -60.0);
                    state.audioPlaying = audio.optBoolean("playing", false);

                    JSONArray bandsArr = audio.optJSONArray("bands");
                    if (bandsArr != null) {
                        int n = Math.min(TelemetryState.NUM_BANDS, bandsArr.length());
                        for (int i = 0; i < n; i++) {
                            state.bands[i] = (float) bandsArr.optDouble(i, 0.0);
                        }
                    }

                    JSONArray appsArr = audio.optJSONArray("apps");
                    List<String> apps = new ArrayList<>();
                    if (appsArr != null) {
                        for (int i = 0; i < Math.min(6, appsArr.length()); i++) {
                            String a = appsArr.optString(i, "").trim();
                            if (!a.isEmpty()) apps.add(a);
                        }
                    }
                    state.audioApps = apps;
                }

                JSONObject sys = root.optJSONObject("sys");
                if (sys != null) {
                    state.host = sys.optString("host", state.host);
                    state.osName = sys.optString("os", state.osName);
                    state.kernel = sys.optString("kernel", state.kernel);
                    state.lanIp = sys.optString("ip", state.lanIp);
                    state.uptimeSec = sys.optLong("uptime", state.uptimeSec);

                    JSONObject cpu = sys.optJSONObject("cpu");
                    if (cpu != null) {
                        state.cpuName = cpu.optString("name", state.cpuName);
                        state.cpuUtil = (float) cpu.optDouble("util", 0.0);
                        state.cpuFreq = (float) cpu.optDouble("freq", 0.0);
                        state.cpuFreqMax = (float) cpu.optDouble("freq_max", 5.0);
                        state.cpuTemp = cpu.isNull("temp") ? 0f : (float) cpu.optDouble("temp", 0.0);
                        state.procCount = cpu.optInt("procs", 0);

                        JSONArray coresArr = cpu.optJSONArray("cores");
                        if (coresArr != null) {
                            float[] c = new float[coresArr.length()];
                            for (int i = 0; i < coresArr.length(); i++) {
                                c[i] = (float) coresArr.optDouble(i, 0.0);
                            }
                            state.cpuCores = c;
                        }
                        JSONArray loadArr = cpu.optJSONArray("load");
                        if (loadArr != null && loadArr.length() >= 3) {
                            state.load1 = (float) loadArr.optDouble(0, 0.0);
                            state.load5 = (float) loadArr.optDouble(1, 0.0);
                            state.load15 = (float) loadArr.optDouble(2, 0.0);
                        }
                    }

                    JSONObject gpu = sys.optJSONObject("gpu");
                    if (gpu != null) {
                        state.hasGpu = true;
                        state.gpuName = gpu.optString("name", "GPU");
                        state.gpuUtil = (float) gpu.optDouble("util", 0.0);
                        state.gpuVramUsed = (float) gpu.optDouble("vram_used", 0.0);
                        state.gpuVramTotal = (float) gpu.optDouble("vram_total", 0.0);
                        state.gpuTemp = gpu.isNull("temp") ? 0f : (float) gpu.optDouble("temp", 0.0);
                        state.gpuPower = gpu.isNull("power") ? 0f : (float) gpu.optDouble("power", 0.0);
                        state.gpuClock = gpu.isNull("clock") ? 0f : (float) gpu.optDouble("clock", 0.0);
                        state.gpuMemClock = gpu.isNull("mem_clock") ? 0f : (float) gpu.optDouble("mem_clock", 0.0);
                        state.gpuFan = gpu.isNull("fan") ? -1f : (float) gpu.optDouble("fan", -1.0);
                    } else {
                        state.hasGpu = false;
                    }

                    JSONObject igpu = sys.optJSONObject("igpu");
                    if (igpu != null) {
                        state.hasIgpu = true;
                        state.igpuName = igpu.optString("name", "iGPU");
                        state.igpuUtil = (float) igpu.optDouble("util", 0.0);
                        state.igpuTemp = igpu.isNull("temp") ? 0f : (float) igpu.optDouble("temp", 0.0);
                        state.igpuPower = igpu.isNull("power") ? 0f : (float) igpu.optDouble("power", 0.0);
                        state.igpuClock = igpu.isNull("clock") ? 0f : (float) igpu.optDouble("clock", 0.0);
                    } else {
                        state.hasIgpu = false;
                    }

                    JSONObject ram = sys.optJSONObject("ram");
                    if (ram != null) {
                        state.ramUsed = (float) ram.optDouble("used", 0.0);
                        state.ramTotal = (float) ram.optDouble("total", 0.0);
                        state.ramPct = (float) ram.optDouble("pct", 0.0);
                        state.swapUsed = (float) ram.optDouble("swap_used", 0.0);
                        state.swapTotal = (float) ram.optDouble("swap_total", 0.0);
                        state.swapPct = (float) ram.optDouble("swap_pct", 0.0);
                    }

                    JSONObject temps = sys.optJSONObject("temps");
                    if (temps != null) {
                        state.nvmeTemp = (float) temps.optDouble("nvme", 0.0);
                        state.ramTemp = (float) temps.optDouble("ram", 0.0);
                        state.wifiTemp = (float) temps.optDouble("wifi", 0.0);
                    }

                    JSONArray fansArr = sys.optJSONArray("fans");
                    List<TelemetryState.FanInfo> fans = new ArrayList<>();
                    if (fansArr != null) {
                        for (int i = 0; i < Math.min(4, fansArr.length()); i++) {
                            JSONObject fo = fansArr.optJSONObject(i);
                            if (fo == null) continue;
                            TelemetryState.FanInfo fi = new TelemetryState.FanInfo();
                            fi.label = fo.optString("label", "FAN");
                            fi.rpm = fo.optInt("rpm", 0);
                            fi.max = fo.optInt("max", 5500);
                            fans.add(fi);
                        }
                    }
                    state.fans = fans;

                    JSONObject disk = sys.optJSONObject("disk");
                    if (disk != null) {
                        state.diskUsed = (float) disk.optDouble("used", 0.0);
                        state.diskTotal = (float) disk.optDouble("total", 0.0);
                        state.diskPct = (float) disk.optDouble("pct", 0.0);
                        state.diskReadMb = (float) disk.optDouble("read_mb", 0.0);
                        state.diskWriteMb = (float) disk.optDouble("write_mb", 0.0);
                    }

                    JSONObject net = sys.optJSONObject("net");
                    if (net != null) {
                        state.netRxBps = net.optLong("rx_bps", 0L);
                        state.netTxBps = net.optLong("tx_bps", 0L);
                        state.netIface = net.optString("iface", "");
                    }

                    JSONObject bat = sys.optJSONObject("bat");
                    if (bat != null) {
                        state.hasBat = true;
                        state.batPct = bat.optInt("pct", 100);
                        state.batPlugged = bat.optBoolean("plugged", true);
                        state.batStatus = bat.optString("status", "AC");
                    } else {
                        state.hasBat = false;
                    }

                    JSONObject media = sys.optJSONObject("media");
                    if (media != null) {
                        state.mediaStatus = media.optString("status", "");
                        state.mediaArtist = media.optString("artist", "");
                        state.mediaTitle = media.optString("title", "");
                    }

                    JSONArray procsArr = sys.optJSONArray("procs");
                    List<TelemetryState.ProcInfo> procs = new ArrayList<>();
                    if (procsArr != null) {
                        for (int i = 0; i < Math.min(5, procsArr.length()); i++) {
                            JSONObject po = procsArr.optJSONObject(i);
                            if (po == null) continue;
                            TelemetryState.ProcInfo pi = new TelemetryState.ProcInfo();
                            pi.name = po.optString("name", "");
                            pi.cpu = (float) po.optDouble("cpu", 0.0);
                            pi.mem = (float) po.optDouble("mem", 0.0);
                            procs.add(pi);
                        }
                    }
                    state.procs = procs;

                    state.pushHistory();
                }
            }
        } catch (Exception ignored) {
        }
    }
}
