package com.parkfour.evrouteplanner.ipc;

import com.parkfour.evrouteplanner.ipc.RouteTripPacket;
import com.parkfour.evrouteplanner.ipc.IRouteTripCallback;

interface IRouteTripService {
    void registerCallback(IRouteTripCallback callback);
    void unregisterCallback(IRouteTripCallback callback);
    RouteTripPacket getLatestTrip();
    // Appended (planner 0.5.1+): post the in-car "open trip" alert; tapping it opens the
    // planner's car app (trip view during a trip, "Where to?" otherwise). Android Auto won't let
    // EV Companion start another app's car app itself. Older planners ignore the call.
    oneway void requestOpenTrip();
}
