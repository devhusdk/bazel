"""Keeps one CPU busy until the given file exists."""
import os
import sys

stop = sys.argv[1]
while not os.path.exists(stop):
    for _ in range(200000):
        pass
