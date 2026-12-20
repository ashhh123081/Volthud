package com.volthud.pcmonitor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class TelemetryState {
    public static final int NUM_BANDS = 24;
    public static final int HISTORY_LEN = 60;

    public static final class FanInfo {
        public String label = "FAN";
        public int rpm = 0;
        public int max = 5500;
    }

    public static final class ProcInfo {
        public String name = "";
        public float cpu = 0f;
        public float mem = 0f;
    }

    public static final class DiscoveredHost {
        public final String name;
        public final String ip;
        public final int port;
        public long lastSeenMs;

        public DiscoveredHost(String name, String ip, int port, long lastSeenMs) {
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.lastSeenMs = lastSeenMs;
        }
    }

    // Connection state
    public volatile boolean connected = false;
    public volatile boolean hasEverConnected = false;
    public volatile String statusText = "SCANNING";
    public volatile String targetHost = "";
    public volatile int targetPort = 8765;
    public volatile int latencyMs = -1;
    public volatile float streamHz = 0f;
    public volatile long lastPacketMs = 0L;

    // System info
    public String host = "ARCH-PC";
    public String osName = "Arch Linux";
    public String kernel = "";
    public String lanIp = "";
    public long uptimeSec = 0L;

    // CPU
    public String cpuName = "CPU";
    public float cpuUtil = 0f;
    public float[] cpuCores = new float[0];
    public float cpuFreq = 0f;
    public float cpuFreqMax = 5.0f;
    public float cpuTemp = 0f;
    public float load1 = 0f, load5 = 0f, load15 = 0f;
    public int procCount = 0;

    // Discrete GPU
    public boolean hasGpu = false;
    public String gpuName = "GPU";
    public float gpuUtil = 0f;
    public float gpuVramUsed = 0f;
    public float gpuVramTotal = 0f;
    public float gpuTemp = 0f;
    public float gpuPower = 0f;
    public float gpuClock = 0f;
    public float gpuMemClock = 0f;
    public float gpuFan = -1f;

    // Integrated GPU
    public boolean hasIgpu = false;
    public String igpuName = "iGPU";
    public float igpuUtil = 0f;
    public float igpuTemp = 0f;
    public float igpuPower = 0f;
    public float igpuClock = 0f;

    // Memory
    public float ramUsed = 0f;
    public float ramTotal = 0f;
    public float ramPct = 0f;
    public float swapUsed = 0f;
    public float swapTotal = 0f;
    public float swapPct = 0f;

    // Extra temps
    public float nvmeTemp = 0f;
    public float ramTemp = 0f;
    public float wifiTemp = 0f;

    // Fans
    public List<FanInfo> fans = new ArrayList<>();

    // Disk
    public float diskUsed = 0f;
    public float diskTotal = 0f;
    public float diskPct = 0f;
    public float diskReadMb = 0f;
    public float diskWriteMb = 0f;

    // Network
    public long netRxBps = 0L;
    public long netTxBps = 0L;
    public String netIface = "";

    // Battery
    public boolean hasBat = false;
    public int batPct = 100;
    public boolean batPlugged = true;
    public String batStatus = "AC";

    // Media
    public String mediaStatus = "";
    public String mediaArtist = "";
    public String mediaTitle = "";

    // Top processes
    public List<ProcInfo> procs = new ArrayList<>();

    // Audio
    public int volume = 0;
    public boolean muted = false;
    public String sinkName = "No Audio";
    public float rms = 0f;
    public float rmsL = 0f;
    public float rmsR = 0f;
    public float peak = 0f;
    public float peakL = 0f;
    public float peakR = 0f;
    public float db = -60f;
    public float[] bands = new float[NUM_BANDS];
    public List<String> audioApps = new ArrayList<>();
    public boolean audioPlaying = false;

    // Local optimistic override timestamp when user drags volume slider
    public volatile long localVolOverrideUntil = 0L;
    public volatile int localVolValue = 0;

    // Ring buffer histories
    public final float[] cpuHist = new float[HISTORY_LEN];
    public final float[] gpuHist = new float[HISTORY_LEN];
    public final float[] ramHist = new float[HISTORY_LEN];
    public final float[] netRxHist = new float[HISTORY_LEN];
    public final float[] netTxHist = new float[HISTORY_LEN];
    public int histHead = 0;
    public int histCount = 0;

    // Discovered LAN hosts
    public final List<DiscoveredHost> discovered = new ArrayList<>();

    public synchronized void pushHistory() {
        cpuHist[histHead] = cpuUtil;
        gpuHist[histHead] = hasGpu ? gpuUtil : igpuUtil;
        ramHist[histHead] = ramPct;
        netRxHist[histHead] = netRxBps;
        netTxHist[histHead] = netTxBps;
        histHead = (histHead + 1) % HISTORY_LEN;
        if (histCount < HISTORY_LEN) histCount++;
    }

    public synchronized void clearAudio() {
        rms = rmsL = rmsR = peak = peakL = peakR = 0f;
        db = -60f;
        audioPlaying = false;
        Arrays.fill(bands, 0f);
    }

    public synchronized void upsertDiscovered(String name, String ip, int port) {
        long now = System.currentTimeMillis();
        for (DiscoveredHost h : discovered) {
            if (h.ip.equals(ip) && h.port == port) {
                h.lastSeenMs = now;
                return;
            }
        }
        discovered.add(new DiscoveredHost(name, ip, port, now));
    }

    public synchronized List<DiscoveredHost> getDiscoveredSnapshot() {
        long cutoff = System.currentTimeMillis() - 15000L;
        for (int i = discovered.size() - 1; i >= 0; i--) {
            if (discovered.get(i).lastSeenMs < cutoff) {
                discovered.remove(i);
            }
        }
        return new ArrayList<>(discovered);
    }
}
