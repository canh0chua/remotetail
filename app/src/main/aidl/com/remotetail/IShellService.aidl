package com.remotetail;

import com.remotetail.IShellCallback;
import com.remotetail.IShellBinaryCallback;

interface IShellService {
    String runShellCommand(String command) = 0;
    void runCommand(String command, IShellCallback callback) = 1;
    void destroyProcess() = 2;
    void runCommandBinary(String command, IShellBinaryCallback callback) = 3;
}
