#!/bin/bash
# Pair and connect a phone over Wireless debugging. You type everything; nothing is saved.
A=~/Android/Sdk/platform-tools/adb
echo "On the phone: Developer options > Wireless debugging > 'Pair device with pairing code'."
read -rp "Pairing address shown there (IP:port): " PAIR
"$A" pair "$PAIR" || exit 1
echo
echo "Now the main Wireless debugging screen shows 'IP address & Port' (a different port)."
CONN=""
while [ -z "$CONN" ]; do read -rp "That address (IP:port): " CONN; done
"$A" connect "$CONN" && "$A" devices -l
