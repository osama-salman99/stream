#!/usr/bin/env python3
"""Reads what the TV's screen holds (a uiautomator dump).
ui.py texts <file>            every text on the screen, one per line
ui.py words <file>            the same plus what the screen says to a screen reader (cards on the TV's home screen)
ui.py find <file> <pattern>   the middle of the first thing whose text matches (case ignored), as "x y"
"""
import re
import sys
import xml.etree.ElementTree as ET

nodes = list(ET.parse(sys.argv[2]).getroot().iter('node'))
if sys.argv[1] == 'texts':
    for n in nodes:
        if n.get('text'):
            print(n.get('text'))
elif sys.argv[1] == 'words':
    for n in nodes:
        for k in ('text', 'content-desc'):
            if n.get(k):
                print(n.get(k))
else:
    for n in nodes:
        if re.search(sys.argv[3], n.get('text') or '', re.I):
            x1, y1, x2, y2 = map(int, re.findall(r'\d+', n.get('bounds')))
            print((x1 + x2) // 2, (y1 + y2) // 2)
            sys.exit(0)
    sys.exit(1)
