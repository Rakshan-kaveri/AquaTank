# AquaTank relay

Lets the AquaTank app reach both ESP32s from anywhere. One Python file, no extra packages, about 20 MB of RAM.

```
ESP32  --(HTTPS, "anything for me?")-->  relay  <--(HTTPS)--  app
```

## Install

On a Debian or Ubuntu VM:

```bash
git clone https://github.com/Rakshan-kaveri/AquaTank.git
cd AquaTank/server
sudo bash install.sh
```

**Google Cloud:** first open *VM instance → Edit → Firewall* and tick **Allow HTTP traffic** and **Allow HTTPS traffic**. Give the VM a static IP, otherwise its address can change when it is stopped and started.

Then, on the home WiFi with both boards on, paste the printed pairing code in the app: **Settings → Connection → Internet access**.

| Command | What it does |
|---|---|
| `sudo bash install.sh` | Free address made from the VM's IP (`aquatank.1-2-3-4.sslip.io`), HTTPS by Caddy and Let's Encrypt |
| `sudo bash install.sh tank.example.com` | Your own address, already pointing at the VM |
| `sudo bash install.sh --tunnel tank.example.com` | Behind a Cloudflare Tunnel you already run: no open ports. Point the tunnel at `http://localhost:8787` |
| `sudo bash install.sh --code` | Show the pairing code again |
| `sudo bash install.sh --new-key` | New key. Old phones and boards are locked out until they are paired again |
| `sudo bash install.sh --remove` | Remove it |

It leaves other sites on the VM alone. If another web server already uses ports 80 and 443, it changes nothing there and says what to forward.

**Moving to another VM:** install it there and paste the new pairing code in the app at home. That's all.

## Security

- The pairing code is `https://address/#house-key`. The house key is only on the server and on paired phones. **Anyone who has it can run the pump.**
- The ESP32s get a key derived from it that can only answer. It can't give commands.
- The relay listens on `127.0.0.1` only, runs without privileges and logs no addresses.
- Requests are passed only to a fixed list of endpoints. WiFi, key and sensor endpoints can't be reached from the internet.
- Commands are never queued for later. A board that isn't connected gets nothing.

## Check it

`https://your-address/healthz` answers `{"ok": true, ...}`. Logs: `journalctl -u aquatank-relay -n 30`.
