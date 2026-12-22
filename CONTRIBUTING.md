# Contributing

Thank you for looking. A few things make a change easy to accept.

- **Run `tools/selftest.sh`** before you send a change. It must end with `ALL PASS`. Add a test for what you
  change: the tests are plain Java with a `check(condition, "what this proves")` line each.
- **No new dependencies.** The app builds from `android.jar` and the sources in this repository.
- **Privacy rules are part of the design.** The app never sends anything to its authors, and a new network
  request needs a line in the privacy page saying who receives what.
- **Never commit data from a real vehicle or person**: no recorded Bluetooth traffic, device addresses, serial
  numbers, account data, phone numbers or places you ride. Tests use made-up values.
- **Never commit files that belong to someone else**: no other maker's apps, firmware, map data or images.
- One change per pull request, with a description of what the rider will see differently.

Bugs: use "Report a problem" in the app (it shows you everything it will send), or open an issue.
