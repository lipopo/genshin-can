package com.teyvat.companion.core.shizuku;

interface IShizukuShellService {
    // Reserved by Shizuku for stopping UserService when version changes or unbinding
    void destroy() = 16777114;

    void exit() = 1;
    int getUid() = 2;
    String execShell(String command, long timeoutMs) = 3;
    String readTextFile(String path, int maxBytes) = 4;
    String listDir(String path) = 5;
    boolean copyFile(String srcPath, String dstPath) = 6;
    boolean gamepadConnect() = 7;
    void gamepadDisconnect() = 8;
    boolean gamepadIsConnected() = 9;
    boolean gamepadSetState(float lx, float ly, float rx, float ry, float lt, float rt, int dpad, int buttonsMask) = 10;
    boolean gamepadReset() = 11;
    String captureScreenBase64Jpeg(int maxWidth, int quality) = 12;
}
