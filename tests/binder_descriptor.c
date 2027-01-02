// SPDX-License-Identifier: GPL-3.0-only
#define main binder_guest_main
#include "../guest-probe/binder_probe.c"
#undef main
#include <assert.h>

int main(void) {
    static const char name[] = "android.os.IServiceManager";
    uint8_t message[60] = {26};
    for (size_t i = 0; i < sizeof(name) - 1; i++) message[4 + 2*i] = name[i];
    assert(manager_descriptor(message, sizeof(message)));
    for (int n = -1; n < 60; n++) assert(!manager_descriptor(message, n));
    assert(!manager_descriptor(message, 61));
    for (size_t i = 0; i < 58; i++) {
        message[i] ^= 1;
        assert(!manager_descriptor(message, sizeof(message)));
        message[i] ^= 1;
    }
    puts("Binder String16 descriptor tests passed");
    return 0;
}
