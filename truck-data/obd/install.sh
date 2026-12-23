#!/bin/sh
# Run on the Pi (aa-proxy-rs image) from the folder holding truck-obd and S96truck-obd:
#   sh install.sh
set -e
mkdir -p /data/truck-obd
cp truck-obd /data/truck-obd/truck-obd
chmod 755 /data/truck-obd/truck-obd
cp S96truck-obd /etc/init.d/S96truck-obd
chmod 755 /etc/init.d/S96truck-obd
/etc/init.d/S96truck-obd restart
sleep 3
echo "--- log ---"
cat /tmp/truck-obd.log
