package club.touchtech.openmemeband.screen;

/** Runs with the shell's rights through Shizuku: see ShellScreen. */
interface IShellScreen {
    // Shizuku calls this one to end the process.
    void destroy() = 16777114;

    /** Makes the hidden screen and opens the app on it. Null when it worked, else what went wrong. */
    String start(int width, int height, int below, int dpi, String component) = 1;

    /** The screen as a JPEG of at most maxBytes. Empty when nothing has changed since the last one, unless always is set. small: two thirds of the size. */
    byte[] frame(int maxBytes, boolean always, boolean small) = 2;

    void tap(int x, int y) = 3;

    void swipe(int x0, int y0, int x1, int y1, int ms) = 4;

    void stop() = 5;

    /** Where the app is now (a RouteGuard.Place), and "+" after it when it has a foreground service. */
    String look(String app) = 6;

    /** The hidden screen is taller than the pictures by this much: what the app keeps at its bottom stays off the watch. */
    void shape(int below, int dpi) = 7;

    /** Ids and places of the app's visible views, without any text: for finding what's in the way. */
    String views(String app) = 8;
}
