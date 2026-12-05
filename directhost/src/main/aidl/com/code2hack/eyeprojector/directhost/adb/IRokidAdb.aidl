package com.code2hack.eyeprojector.directhost.adb;

interface IRokidAdb {
    boolean connected(String address, int port);
    String command(String action, String address, int port, String requestId, String pairingCode);
}

