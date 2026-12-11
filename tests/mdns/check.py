#!/usr/bin/env python3
"""Host regression: python3 tests/mdns/check.py <patched-shairport-sync-source>.

Exercises the Android callbacks with the real upstream registry, replacing JNI
with an in-memory stand-in for Engine's type-keyed NsdManager registrations.
Requires a C compiler, no Android device.
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

source = Path(sys.argv[1]).resolve()
android = (source / "android.c").read_text()
callbacks = android.split("static int android_start(void)", 1)[1].split("mdns_backend mdns_android", 1)[0]
callbacks = "static int android_start(void)" + callbacks
harness = r'''
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include "mdns_registry.h"

static mdns_record_set advertised;
static int publishes, removals;
typedef struct mock_jni *JNIEnv;
struct mock_jni { void (*CallStaticVoidMethod)(JNIEnv *, int, int); };
static void remove_all(JNIEnv *env, int cls, int method) {
  (void)env; (void)cls; (void)method;
  mdns_set_init(&advertised);
  removals++;
}
static struct mock_jni functions = {remove_all};
static JNIEnv mock_env = &functions;
static int engine_class, unpublish_method;
static JNIEnv *attach(int *attached) { *attached = 0; return &mock_env; }
static void detach(JNIEnv *env, int attached) { (void)env; (void)attached; }
static void publish(JNIEnv *env, const mdns_service_record *rec) {
  (void)env;
  assert(mdns_set_put(&advertised, rec, NULL) >= 0);
  publishes++;
}
'''
harness += callbacks
harness += r'''
int main(void) {
  assert(android_start() == 0);
  mdns_service_record raop, airplay, actual;
  assert(mdns_record_init(&raop, "_raop._tcp", "AABBCCDDEEFF@Show", 5000) == 0);
  assert(mdns_record_add(&raop, "vs=5.8.2") == 0);
  assert(mdns_record_init(&airplay, "_airplay._tcp", "Show", 7000) == 0);
  assert(mdns_record_add(&airplay, "model=ShairportSync") == 0);
  // Services created before backend start must be replayed, with their own ports/TXT.
  assert(mdns_registry_put(&raop, NULL) >= 0);
  assert(mdns_registry_put(&airplay, NULL) >= 0);
  mdns_publisher publisher = {android_publish, android_unpublish, NULL};
  mdns_registry_set_publisher(&publisher);
  assert(publishes == 2 && advertised.count == 2);
  assert(mdns_record_equal(&advertised.rec[0], &raop));
  assert(mdns_record_equal(&advertised.rec[1], &airplay));
  // Unchanged records must not re-register; changed records replace the same type.
  assert(mdns_registry_put(&airplay, NULL) >= 0 && publishes == 2);
  assert(mdns_record_set_instance(&airplay, "Show renamed") == 0);
  assert(mdns_record_set_port(&airplay, 7001) == 0);
  assert(mdns_record_add(&airplay, "flags=1") == 0);
  assert(mdns_registry_put(&airplay, NULL) >= 0);
  assert(publishes == 3 && advertised.count == 2);
  assert(mdns_record_equal(&advertised.rec[1], &airplay));
  // Removing either service must not lose its sibling. Also exercises snapshot
  // inside the callback: a registry-lock deadlock fails the subprocess timeout.
  assert(mdns_registry_remove("_raop._tcp") == 0);
  assert(removals == 1 && advertised.count == 1);
  assert(mdns_record_equal(&advertised.rec[0], &airplay));
  assert(mdns_registry_put(&raop, NULL) >= 0);
  assert(mdns_registry_remove("_airplay._tcp") == 0);
  assert(removals == 2 && advertised.count == 1);
  assert(mdns_record_equal(&advertised.rec[0], &raop));
  assert(mdns_registry_get("_raop._tcp", &actual) == 0);
  assert(mdns_record_equal(&actual, &raop));
  mdns_registry_clear();
  assert(removals == 3 && advertised.count == 0);
  mdns_registry_set_publisher(NULL);
  puts("PASS Android mDNS registry: replay, update, independent removal, shutdown");
}
'''
with tempfile.TemporaryDirectory(prefix="shairport-mdns-check-") as temporary:
    c = Path(temporary) / "check.c"
    c.write_text(harness)
    exe = Path(temporary) / "check"
    subprocess.run([
        os.environ.get("CC", "cc"), "-std=c11", "-Wall", "-Wextra", "-Werror", "-pthread",
        "-I" + str(source / "mdns"), str(c),
        *[str(source / "mdns" / (name + ".c")) for name in
          ("mdns_record", "mdns_record_set", "mdns_registry")],
        "-o", str(exe),
    ], check=True, timeout=30)
    subprocess.run([str(exe)], check=True, timeout=10)
