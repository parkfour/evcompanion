# Car Companion Privacy Policy

Effective date: December 28, 2026

The published copy of this policy is at https://parkfour.com/apps/evcompanion/privacy.html.

Car Companion ("the app") is developed by Park Four, LLC ("we", "us"). It was
previously named EV Companion. This policy explains
what information the app handles, where it goes, and the choices you have.

**The short version:** the app has no accounts, no ads, no analytics and no server of its own.
Your vehicle data stays on your phone. The only data that leaves your phone is (1) your
location, sent to a public directory to find nearby EV chargers or gas stations, and (2) a
feedback or debug log, and only when you choose to send one.

## Information the app handles

### Vehicle data (stays on your device)
When you connect the app to an OBD-II Bluetooth adapter in your car, it reads vehicle
information such as battery state of charge, voltage, current, power, temperatures, charging
status, engine and fuel readings, trouble codes, speed and odometer. This data is shown on your phone and on your car's display through
Android Auto. It is processed on your device and is not sent to us or to anyone else unless
you choose to share a debug log (see below).

The app also reads your vehicle identification number (VIN), if your car reports it, only to tell
your cars apart. The app does not save it, leaves the car's reply out of debug logs, and shares it
only with Trip Companion on the same phone (see "Other Park Four apps on your phone").

### Location
With your permission, the app uses your device's location to show EV charging stations
(for an EV) or gas stations (for a gas or diesel car) near you on the Android Auto screen.

**With an EV selected,** it sends your location (latitude and longitude)
to the U.S. Department of Energy's **Alternative Fuel Stations API** (developer.nlr.gov,
operated by the National Laboratory of the Rockies, formerly NREL), asking for charging
stations within about 25 miles (40 km). If that service has no stations for your area (for
example outside the US and Canada) or can't be reached, the app sends the same request to
**Open Charge Map** (api.openchargemap.io) instead.

**With a gas or diesel car selected,** it sends your location, rounded to about 100 meters, to a
public **Overpass** server that searches OpenStreetMap: overpass-api.de, or if that one can't be
reached, overpass.kumi.systems or overpass.private.coffee. The last list of stations, and the
place it was requested for, is kept on your phone so that the app asks less often.

These services see the location in the
query and your device's IP address, as with any internet request. We do not receive or store
your location. All of them are operated independently of us; see
https://afdc.energy.gov/data_download, https://openchargemap.org and
https://wiki.openstreetmap.org/wiki/Overpass_API for information about them.

If you tap a charger or gas station to navigate to it, the app passes its location to the
navigation app you use (for example Google Maps or Waze), which handles it under its own
privacy policy.

You can deny or revoke location permission at any time in Android Settings. The rest of the
app keeps working without it; only the nearby charger and gas station lists will be unavailable.

### Bluetooth
The app uses Bluetooth only to find and connect to your OBD-II adapter and any optional
sensors you pick (for example a 12V battery monitor). It lists nearby and paired Bluetooth
devices so that you can pick them. It remembers only the devices you picked, and does not
transmit the list, except inside a debug log you choose to send (see below).

### Debug logs and feedback (only if you choose to send them)
Debug logging is off by default (versions before 1.0.0 had it on by default; you can turn it
off in settings). If you turn on "Enable debugging features" in settings,
the app saves logs of the data exchanged with your adapter and sensors in the app's private
storage on your phone. It keeps only the most recent few sessions. These logs may contain
vehicle data, the locations of chargers and gas stations you navigated to, and the names and partial addresses
of nearby Bluetooth devices seen when you scan. GPS positions are logged only if you turn on
"Add GPS data".

When you tap "Share debug log" or "Feedback", the app prepares a message containing the logs
and basic technical details (app version, Android version and phone model) and opens your
phone's share sheet. Nothing is sent until you pick an app (for example, your email app) and
send it yourself. Feedback emails go to apps@parkfour.com. We use them only to diagnose
problems and improve the app, and will delete them on request.

### Other Park Four apps on your phone
If you also install Trip Companion (another Park Four app, previously named EV Route Planner), the two apps can exchange data
directly on your phone: Car Companion shares live vehicle data with it, and shows your planned
trip (destination, distance, arrival time and expected battery level) from it. For a gas or diesel
car the live data includes fuel level, fuel use and engine temperatures. It also includes the VIN, so
that Trip Companion knows which of your cars is connected; that app saves only a one-way
fingerprint of it, not the number. Only apps signed
by Park Four can connect, and the data does not leave your phone through this link.

### Settings
Your app settings (chosen vehicle preset, dashboard layout, and up to ten saved adapters
with the name and setup you gave each car) are stored on
your device. If Android backup is turned on, Android may also save a copy of the app's settings,
imported files and debug logs to your Google account.

## What we don't do
- We don't sell or rent your information.
- We don't use advertising or analytics SDKs, and we don't track you across apps or websites.
- We don't require an account or collect your name, email address or contact list.

## How to delete your data
Car Companion has no accounts, and what the app stores is on your device, plus any copy Android
backup made in your Google account.

1. **Data on your phone:** go to Android Settings > Apps > Car Companion > Storage >
   Clear storage, or uninstall the app. This removes all vehicle data, debug logs and settings
   from the phone. You can delete a backup copy in your Google account's backup settings.
2. **Feedback or debug logs you emailed to us:** email apps@parkfour.com with the subject
   "Delete my Car Companion data" from the address you sent them from. We will delete those
   emails and their attachments within 30 days and confirm by reply.

We keep no other data about you.

## Children
The app is not directed at children under 13, and we do not knowingly collect information
from children.

## Security
Data stored by the app is kept in its private storage, which other apps can't access.
Connections to the charging-station and gas-station services use HTTPS.

## Changes to this policy
If the app's data practices change, we will update this policy and its effective date above.

## Contact
Questions about this policy: apps@parkfour.com
