# System app: how it was tested

On a wiped development phone, 2026-12-25 (builds 2026122501 and 2026122503):

- first start: becomes device owner by itself, kiosk locked, Wi-Fi on
- approval on a test server, then "Loading" until there is a controls app
- main process killed: back in 0.3 s; frozen: killed after about 90 s
- more than 5 crashes in 10 minutes: one restart, reported to the server
- settings changed while the phone was offline arrive when it connects
- certificate renewal, forced with `setprop debug.presto.renew_days 9999`
- a new image without a wipe keeps approval and settings
- a system update sent by the server, twice; the result is reported after the
  restart, also when the server can't be reached at first (build 2026122505)
- lights passed on for the controls app (build 2026122508)

On fresh phones, 2026-12-27:

- the setup screen: Wi-Fi, then the server's address, then approval; Wi-Fi survives a
  restart in the middle; with the server off it stays on the address step and goes on
  once it answers

Not tested yet: low-battery shutdown.
