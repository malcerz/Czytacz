"""Verify host ARM64 native libraries and the separately packaged Hexagon firmware."""
import sys
import struct
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    for name in apk.namelist():
        if name.startswith("lib/arm64-v8a/") and name.endswith(".so"):
            with apk.open(name) as stream:
                header = stream.read(20)
            assert header[:4] == b"\x7fELF", name
            assert header[4:6] == b"\x02\x01", name
            assert struct.unpack_from("<H", header, 18)[0] == 183, f"Not AArch64: {name}"
    with apk.open("assets/qnn/libQnnHtpV73Skel.so") as stream:
        header = stream.read(20)
    assert header[:4] == b"\x7fELF", "Missing Hexagon ELF"
    assert struct.unpack_from("<H", header, 18)[0] == 164, "Not Hexagon"
    print("QNN APK: AArch64 host libraries + separate Hexagon V73 firmware verified")
