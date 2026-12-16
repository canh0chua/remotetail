package com.remotetail;

import com.remotetail.IShellCallback;

interface IShellService {
    String runShellCommand(String command) = 0;
        void runCommand(String command, IShellCallback callback) = 1;
        void destroyProcess() = 2;
}