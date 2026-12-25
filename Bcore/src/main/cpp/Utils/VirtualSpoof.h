#pragma once

void setDeviceSpoofValues(
        const char *manufacturer,
        const char *brand,
        const char *model,
        const char *device,
        const char *product,
        const char *fingerprint,
        const char *serial);

/**
 * Enables or disables fake-root __system_property_get spoofing for the current process.
 * Implemented in VirtualSpoof.cpp.
 */
void setFakeRootPropertySpoof(bool enabled);
