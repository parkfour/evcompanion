package com.parkfour.evrouteplanner.ipc;

import com.parkfour.evrouteplanner.ipc.RouteTripPacket;
import com.parkfour.evrouteplanner.ipc.IRouteTripCallback;

interface IRouteTripService {
    void registerCallback(IRouteTripCallback callback);
    void unregisterCallback(IRouteTripCallback callback);
    RouteTripPacket getLatestTrip();
}
