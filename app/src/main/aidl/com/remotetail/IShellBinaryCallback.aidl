package com.remotetail;

interface IShellBinaryCallback {
    void onChunk(in byte[] bytes);
    void onFinished(int exitCode);
}
