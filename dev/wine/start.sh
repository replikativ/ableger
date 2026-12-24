Xvfb :1 -screen 0 1400x900x24 >/dev/null 2>&1 & sleep 2; export DISPLAY=:1; openbox >/dev/null 2>&1 &
until_window() { until xdotool search --name "$1" >/dev/null 2>&1; do sleep 0.3; done; date +"%s $1" >> /tmp/started; }
date +"%s begin" > /tmp/started
cd "/w/p/drive_c/Program Files"
wine Notepad++/notepad++.exe >/tmp/npp.log 2>&1 & until_window 'Notepad'
wine HeidiSQL/heidisql.exe >/tmp/heidi.log 2>&1 & until_window 'Session manager'
wine /w/Invoice.exe >/tmp/inv.log 2>&1 & until_window 'Invoices [0-9]'
xdotool search --name 'Session manager' windowmove 740 330; xdotool search --name 'Invoices [0-9]' windowactivate
touch /tmp/ready; sleep 1000
