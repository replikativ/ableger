Xvfb :1 -screen 0 1400x900x24 >/dev/null 2>&1 & sleep 1; openbox >/dev/null 2>&1 &
wine /w/h64.exe > /dev/null 2>&1 & sleep 3
cd "/w/p/drive_c/Program Files/HeidiSQL"; a=$(date +%s%N)
wine heidisql.exe >/dev/null 2>&1 &
until xdotool search --name 'Session manager' >/dev/null 2>&1; do sleep 0.2; done; echo "window after $(( ($(date +%s%N)-a)/1000000 )) ms"
