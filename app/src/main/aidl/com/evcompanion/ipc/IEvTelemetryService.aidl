package com.evcompanion.ipc;

import com.evcompanion.ipc.EvTelemetryPacket;
import com.evcompanion.ipc.IEvTelemetryCallback;

interface IEvTelemetryService {
    void registerCallback(IEvTelemetryCallback callback);
    void unregisterCallback(IEvTelemetryCallback callback);
    EvTelemetryPacket getLatestTelemetry();
}
