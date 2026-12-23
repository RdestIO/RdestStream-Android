# com.herohan:UVCAndroid. Its AAR already ships keep rules for com.herohan.uvcapp.** and
# com.serenegiant.usb.**; these are belt and braces. libUVCCamera.so reaches back into Java by name
# (UVCCamera/UVCControl fields, the IFrameCallback/IStatusCallback/IButtonCallback methods), so a
# shrunk or renamed member breaks only at runtime, on a device with a grabber plugged in. The library
# is small: keep all of it.
-keep class com.serenegiant.** { *; }
-keep class com.herohan.** { *; }

# The library depends on cn.hutool:hutool-core for one MIME-type lookup on its still-image path, which
# the grabber never uses. hutool references JDK classes Android does not have; without this R8 stops
# a minified (release) build on missing classes.
-dontwarn cn.hutool.**
