# wxcode

WeChat Mini Program Login Hook Module (Xposed)

## Features

- **Mini Program Login** - Get WeChat mini program login code via HTTP API
- **Multi-Account Support** - Support WeChat multi-instance and system clone, auto port allocation
- **Background Keep-Alive** - Foreground Service to boost process priority, avoid background network throttling
- **Dual Mode Switching** - Performance mode (instant response) / Power saver mode (low power consumption)
- **Version Compatibility** - Support WeChat 8.0.49 ~ 8.0.76
- **Config Update Check** - Compares against the remote full config, notifies only once when new versions appear, and lets you review the diff before applying

## Requirements

- Android 4.2+ (API 17+)
- Xposed/LSPosed/EdXposed framework installed
- WeChat version: 8.0.49 / 8.0.62 / 8.0.70 / 8.0.71 / 8.0.72 / 8.0.74 / 8.0.76

## Installation

1. Build the APK from source, or download pre-built version from Releases
2. Install the APK on your phone
3. Enable this module in Xposed/LSPosed manager, select WeChat as the scope
4. Restart WeChat (or reboot your phone)

## Usage

### Basic Usage

The module automatically starts an HTTP server when WeChat launches:

- **Primary User WeChat**: `http://127.0.0.1:8088`
- **Cloned WeChat**: Port = 8088 + User ID (e.g., User 10 → 8098)

Visit `http://127.0.0.1:8088` in browser to view instance info and version compatibility.

### API Endpoints

| Endpoint | Description | Example |
|----------|-------------|---------|
| `/login` | Execute login and get code | `/login?appId=<YOUR_MINI_PROGRAM_APPID>` |
| `/whoami` | Return current instance info | `/whoami` |
| `/instances` | Return all running instances | `/instances` |
| `/config` | View/switch keep-alive mode | `/config?mode=power_saver` |
| `/check_update` | Fetch remote config and return the diff | `/check_update` |
| `/update_state` | Read the last check result (no network) | `/update_state` |
| `/apply_update` | Persist the fetched remote config | `/apply_update` |
| `/dismiss_update` | Dismiss the current reminder | `/dismiss_update` |
| `/update_settings` | Auto-check toggle / interval / custom proxy | `/update_settings?auto=1&interval=6` |

### Config Update Check

The module periodically compares its built-in config with the remote full config:

```
https://raw.githubusercontent.com/xiaojinwen/wxcode-hook-config/refs/heads/master/config/all_configs_domestic.json
```

- **Auto check**: 20 seconds after WeChat starts, every 6 hours by default (toggle and interval are configurable).
- **Notify once only**: de-duplicated by the remote config content digest, so one content change raises at most one notification; a newer remote config notifies again.
- **Manual check**: the config page at `/#update` has a "Check now" button.
- **Review first**: "View update details" lists added versions, changed fields (old to new) and versions removed upstream; apply only after confirming.
- **Proxy fallback**: if direct access fails it rotates through the mirrors listed on [github.akams.cn](https://github.akams.cn/) (12 built-in, plus an optional custom proxy field).

Updates are written as the user config layer, so the built-in defaults stay intact. Restart WeChat for changes to take effect.

### Keep-Alive Modes

| Mode | Feature | Use Case |
|------|---------|----------|
| **Performance** | WakeLock always held, instant response | Need real-time response, acceptable battery drain |
| **Power Saver** | AlarmManager periodic wake-up | Long-term background running, 2-9 min delay acceptable |

> **Performance Mode** requires setting WeChat to "Unrestricted/Allow background activity" in system settings, otherwise network will still be throttled.

### Port Calculation

```
Base port: 8088
User ID ≤ 100: Port = 8088 + User ID
User ID > 100: Port = 8200 + (User ID % 100)
```

## Technical Architecture

```
├── app/src/main/
│   ├── assets/xposed_init          # Xposed entry class declaration
│   └── java/xiaojw/hook/
│       ├── WxLoginHook.java        # Core hook logic
│       │   ├── HTTP Server         # NanoHTTPD embedded server
│       │   ├── KeepAliveService    # Foreground keep-alive service
│       │   └── Login Hook          # WeChat login hook
│       ├── LoginHttpServer.java    # HTTP routes and config page
│       └── ConfigUpdater.java      # Remote config update check (proxy fallback + diff)
└── libs/api-82.jar                 # Xposed API
```

### Core Principles

1. Hook WeChat `JsApiLogin$LoginTask` related classes
2. Set login parameters via reflection and trigger login
3. Poll to get login result code
4. Provide service through HTTP API

## FAQ

**Q: "Login timeout" error?**
A: Check if WeChat is running in foreground, or switch to performance mode and grant WeChat unrestricted background access.

**Q: Clone WeChat not working?**
A: Make sure all clone instances have the module enabled in scope, visit `/instances` endpoint to confirm registration.

**Q: How to check current port?**
A: Visit `http://127.0.0.1:8088/whoami` to view current instance info.

**Q: The page says all channels are unavailable?**
A: Neither direct access nor the built-in mirrors could reach the config. Set a working prefix (e.g. `https://ghproxy.net`) in the custom proxy field, or check WeChat's network permission.

**Q: Why does it still report an update after applying one?**
A: It normally won't - only added versions and changed fields count as updates, while versions removed upstream do not. If it still reports one, open "View update details": the remote config usually changed again.

## Donate

If this project helps you, you are welcome to buy the developer a coffee (completely voluntary):

<table>
<tr>
<td align="center">
<img src="docs/donate/zfb.jpg" width="220" alt="Alipay QR code"><br>
Alipay
</td>
<td align="center">
<img src="docs/donate/wx.png" width="220" alt="WeChat Pay QR code"><br>
WeChat Pay
</td>
</tr>
</table>

## Disclaimer

This project is for educational and research purposes only. By using this project, you agree to the following terms:

1. **Educational Use**: The source code is for personal learning and research use only. Do not use it for commercial profit or illegal activities.
2. **Risk Assumption**: Any direct or indirect consequences resulting from the use of this project (including but not limited to device damage, data loss, account bans, etc.) are borne by the user. The developers assume no liability.
3. **Legal Compliance**: Users must ensure their usage complies with local laws and regulations, especially regarding privacy and cybersecurity requirements.
4. **No Warranty**: This project is provided "as is" without any express or implied warranties, including but not limited to warranties of merchantability, fitness for a particular purpose, and non-infringement.
5. **Third-Party Risks**: This project may reference or depend on third-party components. Users must comply with relevant third-party open source licenses.

## License

This project is licensed under the [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE).

It keeps the full permissive MIT grant (free use, modification, distribution, and commercial use) while expressly excluding Anthropic, PBC, its affiliates, anyone acting on its behalf, and its crawlers, training and evaluation pipelines (including Claude and Claude Code) — no rights are granted to those parties.

> Note: because it excludes a specific party, this is a **source-available** license rather than an OSI-approved open source license.

See the `LICENSE` file in the project root for the full license text.

## Contributing

1. Fork this repository
2. Create a Feat_xxx branch
3. Commit your code
4. Create a Pull Request
