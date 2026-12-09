package pl.ruview.c3;

/** State shared between the background service and the screen. */
final class Hub {
    static final MotionEstimator MOTION = new MotionEstimator();
    static volatile boolean running;
    static volatile RvFrame frame;
    static volatile long frameAt;
    static volatile long received, lost;
    static volatile double rate;
    static volatile String message = "";

    static volatile boolean serverRunning;
    private static final StringBuilder SERVER_LOG = new StringBuilder();

    static synchronized void serverLog(String line) {
        SERVER_LOG.append(line).append('\n');
        if (SERVER_LOG.length() > 4000) SERVER_LOG.delete(0, SERVER_LOG.length() - 3000);
    }

    static synchronized String serverLogTail() {
        String[] lines = SERVER_LOG.toString().split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = Math.max(0, lines.length - 8); i < lines.length; i++) out.append(lines[i]).append('\n');
        return out.toString().trim();
    }

    private Hub() {}
}
