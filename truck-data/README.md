# Truck Data

A basic dashboard that shows every bit of vehicle data that aa-proxy-rs on the truck's Pi can see.

## What aa-proxy-rs collects

The car (Sync 3) sends sensor data to Android Auto in `SensorBatch` messages, and aa-proxy-rs sits in the
middle (with `mitm = true`). Out of the box it only publishes a few of those values:

| Built in | Where | Setting |
|---|---|---|
| GPS position, altitude, accuracy, GPS speed, heading | `ws://10.0.0.1/ws/location`, `/ws` topic `location` | `collect_location = true` |
| Vehicle speed | `/ws` topic `speed`, `GET /speed` | `collect_speed = true` |
| Odometer | `/ws` topic `odometer` | `odometer = true` |
| Which sensors the car advertises, head unit make/model | `GET /service-discovery-response` | none |

Everything else in the batch (gear, night mode, parking brake, driving status, fuel, RPM, compass, outside
temperature, lights, doors, accelerometer, gyro, GPS satellites, ...) passes through unpublished. The
`vehicle-data.wasm` hook fills that gap. Which of these the truck actually sends depends on what Sync 3
offers and what the phone asks for; the dashboard lists both ("Car offers", "Phone asked for").

## Parts

* `hook/` — `vehicle-data.wasm`, an aa-proxy-rs WASM hook (Rust). It reads every `SensorBatch` from the car,
  keeps the latest value of each sensor and publishes the lot as JSON on the `/ws` topic `vehicle`
  (max twice a second). It never changes or drops a packet. A client can also send
  `{"type":"script_event","topic":"vehicle_snapshot","payload":""}` to get the current state at once.
* `obd/` — **truck-obd**, a small program for the Pi that reads the engine computer through a USB OBD
  adapter (an OBDLink EX here; any ELM327/STN adapter works) and publishes to the `/ws` topic `obd`:
  every standard OBD-II value the truck supports (RPM, coolant and oil temp, battery voltage, fuel level,
  load, trims, ...), the check-engine light, and stored, pending and permanent fault codes from every
  emissions module (every 30 s). It only reads; it never clears codes.
* `app/` — **Truck Data**, an Android Auto app (Car App Library, list template). It connects to
  `ws://10.0.0.1/ws` over the Pi's Wi-Fi and lists every value, with units. Without the hook it still shows
  the built-in speed/GPS/odometer. It only keeps the connection open while its screen is showing.

Both are built by the "Truck Data Build" workflow and published to the `truck-data-latest` pre-release.

## Install

1. **Hook on the Pi.** Download `vehicle-data.wasm` from the `truck-data-latest` release, join the
   `aa-proxy` Wi-Fi with a laptop and run:
   ```sh
   cat vehicle-data.wasm | ssh root@10.0.0.1 'mkdir -p /data/wasm-hooks && cat > /data/wasm-hooks/vehicle-data.wasm && /etc/init.d/S93aa-proxy-rs restart'
   ```
   (aa-proxy-rs builds newer than v1.3.0 also have WASM Store → Upload hook in the web UI.)
   `mitm = true` must stay on. The log shows `vehicle-data 0.1.0 loaded` when it starts.
2. **Engine data (optional).** Plug the USB OBD adapter into the truck's OBD port and one of the Pi's
   USB-A ports. Download `truck-obd-pi.tar.gz` from the release and, on the `aa-proxy` Wi-Fi, run:
   ```sh
   cat truck-obd-pi.tar.gz | ssh root@10.0.0.1 'cd /tmp && gunzip | tar -x && cd truck-obd-pi && sh install.sh'
   ```
   It starts at every boot from `/etc/init.d/S96truck-obd`; the log is `/tmp/truck-obd.log`. Uses the
   11-bit 500 kbit CAN protocol (all 2008+ North American vehicles, including the F-150).
3. **App on the phone.** Install `TruckData.apk` with KingInstaller + Shizuku (same as the other car apps,
   so Android Auto lists it), add it in Android Auto's Customize launcher, and add Truck Data to
   Tailscale's excluded apps.

## Data format (topic `obd`)

```json
{"tool":"truck-obd 0.1.0","state":"live","adapter":"ELM327 v1.4b STN2230 r5.10.3","adapter_voltage":12.6,
 "values":{"rpm":[1726.0,"rpm"],"coolant_temp":[83.0,"°C"]},"raw":{"55":"8080"},
 "dtc":{"mil":true,"count":2,"stored":["P0420"],"pending":[],"permanent":[]}}
```
`state` is `no_response` while the ignition is off. Overlay example: `{{ws.obd.values.coolant_temp.0}}`.

## Data format (topic `vehicle`)

```json
{"hook":"vehicle-data 0.1.0","now_ms":1765400000000,"batches":123,"sensor_channel":4,
 "requested":{"SPEED":0,"GEAR":0},
 "errors":{},
 "sensors":{"gear":{"gear":"PARK","gear_raw":101,"ts_ms":1765400000000,"count":4},
            "speed":{"speed_e3":13400,"ts_ms":1765400000000,"count":88}}}
```

Field names are the Android Auto protocol's: `_e3` means ×1000 (`speed_e3` is m/s ×1000), `_e7` ×10⁷, etc.
The aa-proxy-rs overlay can use it too, e.g. `{{ws.vehicle.sensors.gear.gear}}`.
