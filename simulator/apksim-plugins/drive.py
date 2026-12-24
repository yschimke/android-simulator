#!/usr/bin/env python3
"""Sends commands to an apksim's --control port and prints each answer: drive.py PORT CMD..."""
import socket
import sys
import time

with socket.create_connection(("127.0.0.1", int(sys.argv[1])), timeout=65) as connection:
    channel = connection.makefile("rw", encoding="utf-8")
    for command in sys.argv[2:]:
        if command.startswith("wait ") and command[5:].isdigit():
            time.sleep(int(command[5:]) / 1000)
            continue
        channel.write(command + "\n")
        channel.flush()
        answer = channel.readline()
        if not answer:
            sys.exit(f"drive.py: no answer to: {command}")
        print(f"{command} -> {answer.rstrip()}")
