package com.evcompanion.ipc;

import com.evcompanion.ipc.EvTelemetryPacket;

interface IEvTelemetryCallback {
    // oneway: a slow or frozen subscriber can never block the service's binder threads.
    oneway void onTelemetryUpdated(in EvTelemetryPacket packet);
}
