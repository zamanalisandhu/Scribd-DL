#!/bin/sh
# Picks Java memory settings from the container's memory limit.
# Small hosts (under 1.5 GB, e.g. Render free 512 MB): a fixed, small Java so Chrome has room
# to print pages; going over the limit makes the host restart the whole server.
LIMIT=$(cat /sys/fs/cgroup/memory.max 2>/dev/null || cat /sys/fs/cgroup/memory/memory.limit_in_bytes 2>/dev/null || echo 0)
case "$LIMIT" in ''|max) LIMIT=0 ;; esac
if [ "$LIMIT" -gt 0 ] 2>/dev/null && [ "$LIMIT" -lt 1610612736 ]; then
  MEM_OPTS="-Xmx160m -Xms48m -XX:MaxMetaspaceSize=100m -XX:CompressedClassSpaceSize=24m \
 -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=32m -XX:TieredStopAtLevel=1"
else
  MEM_OPTS="-XX:MaxRAMPercentage=40 -XX:InitialRAMPercentage=10 -XX:MaxMetaspaceSize=128m"
fi
exec java $MEM_OPTS -XX:+UseSerialGC -Xss512k -XX:+ExitOnOutOfMemoryError $JAVA_EXTRA_OPTS -jar app.jar
