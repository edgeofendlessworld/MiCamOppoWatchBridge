package com.xiaomi.camera.rcs;

import android.os.Bundle;

interface IRemoteControlClient {
    oneway void onStreamingServerStateChanged(int state, in Bundle extras);
    oneway void onStreamingSessionStateChanged(int state, in Bundle extras);
    oneway void customCallback(String extensionName, in Bundle payload);
    Bundle getCustomOptions();
}
