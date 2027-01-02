package com.tcrrry.audioenhancer.usb.model;

/** Shared names for the admission adapter and its phase machine. */
public interface UsbRouteTypes {
    enum Mode { NATIVE, SYSTEM_MIXER, EXCLUSIVE }
    enum Phase { STABLE, QUIESCING, STARTING, FAILED, CLOSED }
}
