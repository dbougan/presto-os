# Presto product configuration.
#
# Inherited by every handheld product (caiman and the emulator) via the
# one-line hook in build/make/target/product/handheld_product.mk
# (patches/build/make/). Add packages, properties, overlays etc. here.

PRESTO_VERSION := 0.1-dev

# Marker property: `adb shell getprop ro.presto.version`
PRODUCT_PRODUCT_PROPERTIES += \
    ro.presto.version=$(PRESTO_VERSION)

# Charge limit in percent (init.presto.rc sets it, the app reports it).
# Plugged in while off, the phone starts instead of showing the battery.
PRODUCT_PRODUCT_PROPERTIES += \
    ro.presto.charge_limit=80 \
    ro.charger_mode_autoboot=true

# Turn the whole display at once when a screen opens in another direction.
# The default turns only the new screen first and the display after the
# animation; entering the kiosk lock right then loses that second step: the
# display stays upright, can't turn any more, and the keyboard is off screen.
PRODUCT_PRODUCT_PROPERTIES += \
    persist.wm.fixed_rotation_transform=false

# Crashes never lead to a settings reset or the factory-reset screen
# (Rescue Party; only user builds have it on).
PRODUCT_PRODUCT_PROPERTIES += \
    persist.sys.disable_rescue=true \
    ro.config.crashrecovery.disable_factory_reset=true

# Becomes device owner at the first start of a fresh phone
# (patches/frameworks/base/0002).
PRODUCT_PRODUCT_PROPERTIES += \
    ro.presto.device_owner=org.presto.system/.Kiosk

# The server's address and the phones' time zone, from presto-site
# (scripts/release.sh). Development builds read server.json instead and set no zone.
PRESTO_SERVER :=
PRESTO_TIME_ZONE :=
-include vendor/presto-os/config/server.mk
PRODUCT_PRODUCT_PROPERTIES += \
    ro.presto.server=$(PRESTO_SERVER) \
    ro.presto.time_zone=$(PRESTO_TIME_ZONE)

PRODUCT_PACKAGES += \
    PrestoSystem \
    PrestoFrameworkOverlay \
    PrestoKeyboardOverlay

# Product SELinux additions.
PRODUCT_PRIVATE_SEPOLICY_DIRS += vendor/presto-os/sepolicy/private

# The USB port only charges, from the start on: GrapheneOS's own setting, 1 is
# MODE_CHARGING_ONLY. Kiosk's device policy alone is applied only when the port
# reports a change: the first cable after a start had data for two seconds.
# Development builds need adb.
ifeq ($(TARGET_BUILD_VARIANT),user)
PRODUCT_PRODUCT_PROPERTIES += \
    persist.security.usb_mode=1
endif

# Never ship the test server's root certificate, nor a build without one.
ifeq ($(TARGET_BUILD_VARIANT),user)
ifneq ($(wildcard vendor/presto-os/apps/System/app/assets/dev-root.crt),)
$(error Presto: the test server's root certificate in a user build)
endif
ifeq ($(wildcard vendor/presto-os/apps/System/app/assets/root.crt),)
$(error Presto: no server root certificate, apps/System/app/assets/root.crt (scripts/new-site.sh))
endif
ifeq ($(PRESTO_SERVER),)
$(error Presto: no server address, config/server.mk (scripts/new-site.sh))
endif
ifeq ($(PRESTO_TIME_ZONE),)
$(error Presto: no time zone, config/server.mk (TIME_ZONE in site.conf, scripts/new-site.sh))
endif
endif

# The controls app.
$(call inherit-product-if-exists,vendor/presto-controls/config/product.mk)
