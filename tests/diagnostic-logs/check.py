#!/usr/bin/env python3
"""Check that the APK includes detailed diagnostics only when explicitly enabled."""
import sys
import zipfile

assert len(sys.argv) == 3 and sys.argv[2] in ("0", "1"), "usage: check.py APK 0|1"
enabled = sys.argv[2] == "1"
with zipfile.ZipFile(sys.argv[1]) as apk:
    dex = b"".join(apk.read(n) for n in apk.namelist() if n.endswith(".dex"))
    for marker in (b"Volume local Android=", b"Volume music observed=", b"Receiver service created"):
        assert (marker in dex) == enabled, f"Kotlin diagnostics mismatch: {marker!r}"
    libraries = [n for n in apk.namelist() if n.endswith("/libshairport_sync.so")]
    assert len(libraries) == 2, "expected both native ABIs"
    for library in libraries:
        native = apk.read(library)
        for marker in (b"Volume protocol SET_PARAMETER", b"Volume protocol GET_PARAMETER",
                       b"Volume protocol INFO", b"Volume player apply"):
            assert (marker in native) == enabled, f"Native diagnostics mismatch: {library}: {marker!r}"
print(f"APK diagnostics {'enabled' if enabled else 'disabled'}: Kotlin and both native ABIs verified")
