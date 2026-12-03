# Everything builds in Docker (see Dockerfile); results land in build/.
# The host's debug keystore, when present, keeps the APK signature stable across builds.
ifneq ($(wildcard $(HOME)/.android/debug.keystore),)
secret := --secret id=debug_keystore,src=$(HOME)/.android/debug.keystore
endif

# Opt in to detailed Kotlin and native volume diagnostics; normal builds stay quiet.
DIAGNOSTIC_LOGS ?= 0

.PHONY: all install plugin jnilibs src clean

all:
	docker build $(secret) --build-arg DIAGNOSTIC_LOGS=$(DIAGNOSTIC_LOGS) --output build .

install: all
	adb install -r build/app-release.apk

plugin:
	docker build --target plugin-out --output build/kiosk-plugin .

jnilibs:
	docker build --build-arg DIAGNOSTIC_LOGS=$(DIAGNOSTIC_LOGS) --target jnilibs --output build/jniLibs .

src:
	docker build --build-arg DIAGNOSTIC_LOGS=$(DIAGNOSTIC_LOGS) --target src --output build/src .

clean:
	rm -rf build
