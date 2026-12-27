package com.code2hack.eyeprojector.directhost;

// One callback per original wake on the shell-owned media connection.
oneway interface IPhoneWakeResult {
    void unavailable();
    void interactive();
}
