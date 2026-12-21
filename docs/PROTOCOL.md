# Phone Agent Protocol v1

The phone runs an HTTP + WebSocket server (default port 8080). The PC Node.js server is the client.
All JSON uses camelCase. Time: `utcMs` (epoch ms), `elapsedNs` (SystemClock.elapsedRealtimeNanos / event.timestamp).

## Auth
`POST /api/login` body `{"username","password"}` -> `{"token":"<hex>","expiresInSec":86400}` or 401.
All other endpoints need header `Authorization: Bearer <token>`; WebSocket uses `?token=<token>`.
Wrong login is rate limited (5 failures -> 60 s lockout, HTTP 429).

## REST (all JSON unless noted)
| Method | Path | Body / Query | Response |
|---|---|---|---|
| GET | /api/info | | `{deviceId,name,manufacturer,model,androidVersion,sdkInt,agentVersion,ip,network:{type,ssid,rssi,linkMbps},battery:{...},storage:{totalBytes,freeBytes},permissions:{<perm>:bool}}` |
| GET | /api/sensors | | `[{id,name,vendor,type,typeName,unit,maxRange,resolution,minDelayUs,powerMa,channels}]`  `id` is the index in `SensorManager.getSensorList(TYPE_ALL)` |
| GET | /api/battery | | `{percent,charging,plugged,tempC,voltageMv,health,utcMs}` |
| GET | /api/location | | last fix `{lat,lon,alt,speed,bearing,accuracy,provider,utcMs}` or `{}` |
| GET | /api/network | | `{type,ssid,rssi,linkMbps,cellular:[{sim,networkType,dbm,level,operator}]}` |
| GET | /api/sims | | `[{subscriptionId,slot,carrier,number,countryIso,isDefaultSms,isDefaultVoice,isDefaultData}]` |
| GET | /api/calls/state | | `{state:"idle"\|"ringing"\|"offhook",number,subscriptionId,speaker:boolean,muted:boolean}` |
| POST | /api/calls/dial | `{number,subscriptionId?}` | `{ok:true}` (CALL_PHONE) |
| POST | /api/calls/answer | | `{ok}` (ANSWER_PHONE_CALLS) |
| POST | /api/calls/end | | `{ok}` (reject if ringing, hang up otherwise) |
| POST | /api/calls/speaker | `{on}` | `{ok}` |
| POST | /api/calls/mute | `{on}` | `{ok}` |
| GET | /api/calls/log | `?limit=50` | `[{number,name,type:"incoming"\|"outgoing"\|"missed"\|"rejected",durationSec,utcMs,subscriptionId}]` |
| GET | /api/sms | `?box=inbox\|sent\|all&limit=50&before=<utcMs>` | `[{id,address,body,utcMs,type:"inbox"\|"sent",subscriptionId,read}]` |
| POST | /api/sms/send | `{to,text,subscriptionId?}` | `{ok:true,parts:n}` ; delivery result arrives as WS event `sms.sent` |
| POST | /api/flashlight | `{on}` | `{ok}` |
| POST | /api/vibrate | `{ms}` or `{pattern:[0,200,100,200]}` | `{ok}` |
| POST | /api/volume | `{stream:"music"\|"ring"\|"call",level:0-100}` | `{ok}` |
| POST | /api/tts | `{text}` | `{ok}` speak on phone speaker |
| GET | /api/camera/snapshot | `?facing=back\|front&quality=80` | `image/jpeg` |
| GET | /api/contacts | `?q=&limit=100` | `[{name,numbers:[...]}]` |

Errors: `{ok:false,error:"code",message:"..."}` with 4xx/5xx. `error` = `permission_denied` when the Android runtime permission is missing (message names the permission).

## WebSocket `/ws?token=...`
Text frames = JSON `{type,...}`. Binary frames = audio (see below).

### Client -> phone
* `{"type":"sensors.subscribe","sensors":[{"id":3,"rateHz":50}, ...]}` replaces the subscription set. `rateHz<=0` or missing = SENSOR_DELAY_NORMAL. Empty array = unsubscribe all.
* `{"type":"location.start","intervalMs":1000}` / `{"type":"location.stop"}`
* `{"type":"battery.start","intervalMs":5000}` / `battery.stop` (battery also pushed on change)
* `{"type":"network.start","intervalMs":2000}` / `network.stop`
* `{"type":"audio.start","sampleRate":16000}` start mic capture, phone sends binary frames. `{"type":"audio.stop"}`
* `{"type":"speaker.start","sampleRate":16000}` phone starts AudioTrack; every binary frame client->phone is played. `{"type":"speaker.stop"}`
* `{"type":"ping","t":<number>}` -> `{"type":"pong","t":<same>,"utcMs":..,"elapsedNs":..}` (used for RTT + clock offset)

### Phone -> client (text)
* `{"type":"hello","deviceId","name","agentVersion"}` right after connect
* `{"type":"sensor","id":3,"name":"...","typeName":"accelerometer","unit":"m/s2","batch":[{"seq":1,"utcMs":..,"elapsedNs":..,"acc":3,"v":[x,y,z]}, ...]}`  batches are flushed every ~100 ms; `seq` increases by 1 per sample per sensor (gaps = lost samples); `rateActualHz` is added to each message.
* `{"type":"battery", ...same as GET /api/battery}`
* `{"type":"location", ...same as GET /api/location}`
* `{"type":"network", ...}`
* `{"type":"call.state","state","number","subscriptionId"}`
* `{"type":"sms.received","id","address","body","utcMs","subscriptionId"}` (real-time, from SMS_RECEIVED broadcast)
* `{"type":"sms.sent","to","status":"sent"\|"delivered"\|"failed","error"?,"subscriptionId"}`
* `{"type":"error","message"}`

### Audio frames
Binary frame = raw PCM 16-bit little endian mono at the `sampleRate` requested (phone->client mic, client->phone speaker). No header.

## mDNS / discovery
Not required. User types IP + port + username + password into the PC panel.
