package com.parkfour.evrouteplanner.ipc;

import com.parkfour.evrouteplanner.ipc.RouteTripPacket;

oneway interface IRouteTripCallback {
    void onTripUpdated(in RouteTripPacket packet);
}
