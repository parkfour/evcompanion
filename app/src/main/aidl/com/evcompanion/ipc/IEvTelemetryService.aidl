package com.evcompanion.ipc;

import com.evcompanion.ipc.EvTelemetryPacket;
import com.evcompanion.ipc.IEvTelemetryCallback;

interface IEvTelemetryService {
    void registerCallback(IEvTelemetryCallback callback);
    void unregisterCallback(IEvTelemetryCallback callback);
    EvTelemetryPacket getLatestTelemetry();
    // Appended (EV Companion 0.22.0+): post the in-car "Back to EV Companion" alert; tapping it
    // opens EV Companion's car app. Android Auto won't let the planner start another app's car
    // app itself. Older EV Companions ignore the call.
    oneway void requestOpenDashboard();
}
