#!/system/bin/sh
# run-broker.sh [front|back]
D=/data/local/tmp
[ -f $D/broker.pid ] && kill $(cat $D/broker.pid) 2>/dev/null
rm -f $D/broker.log
CLASSPATH=$D/broker.jar nohup setsid app_process / com.virtualcamera.broker.Broker "$@" > $D/broker.log 2>&1 < /dev/null &
i=0
while [ $i -lt 120 ]; do
  grep -q . $D/broker.log 2>/dev/null && break
  sleep 1; i=$((i+1))
done
pgrep -f com.virtualcamera.broker.Broker | head -1 > $D/broker.pid
cat $D/broker.log
