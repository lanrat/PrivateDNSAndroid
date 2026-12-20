# Privacy policy

Private DNS Quick Toggle (`com.vorsk.privatednstoggle`) collects no personal data and contains no analytics, ads or tracking.

## What stays on your device
- The DNS servers you add and the app's options are stored only on your device.
- Backups are written only to a file you choose, and read only from a file you pick.

## Wi-Fi network names
Only if you turn on "Turn Private DNS off on chosen Wi-Fi networks": the app reads the name of the Wi-Fi network the device is on and compares it with the names you listed. Android treats that name as location data, so this needs the location permission ("Allow all the time", as the app mostly isn't open when the network changes). The app does not request or use your position, and neither the network name nor the list is sent anywhere. The list is stored on your device and is part of the backups you make.

## Network use
The app has the Internet and network state permissions for one reason: to show whether each saved server works. When you open the app, it:
- looks up the names of the servers you added, using your network's DNS servers;
- connects to each of those servers on port 853 (DNS-over-TLS) and sends one DNS query, for `example.com`.

It connects to no other servers. Like any connection, these reveal your IP address to the DNS servers you added and to your network's DNS servers.

## Permissions
- **Change secure system settings** (`WRITE_SECURE_SETTINGS`), granted by you through adb or Shizuku: to change the Private DNS setting.
- **Run at startup**: so that turning Private DNS back on at the time you chose also works after a restart.
- **Internet and network state**: for the server check described above, and to notice network changes for the Wi-Fi option.
- **Location (precise, also in the background) and Wi-Fi state**: only for the Wi-Fi option described above, and only asked for when you turn it on.

## Other apps
Other apps can change Private DNS through this app only if you turn on "Allow other apps to change Private DNS" in its options.

## Contact
Questions about this policy: open an issue at https://github.com/lanrat/PrivateDNSAndroid/issues
