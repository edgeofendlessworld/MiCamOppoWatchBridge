package com.xiaomi.camera.rcs;

import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import com.xiaomi.camera.rcs.IRemoteControlClient;

interface IRemoteControl {
    int register(IRemoteControlClient client);
    void unregister(IRemoteControlClient client);
    void injectKeyEvent(IRemoteControlClient client, in KeyEvent event);
    void injectMotionEvent(IRemoteControlClient client, in MotionEvent event);
    void startStreaming(IRemoteControlClient client, in Bundle extras);
    boolean isStreaming(IRemoteControlClient client);
    void stopStreaming(IRemoteControlClient client, in Bundle extras);
    Bundle customClientRequest(IRemoteControlClient client, String extensionName, in Bundle payload);
    Bundle customRequest(String extensionName, in Bundle payload);
}
