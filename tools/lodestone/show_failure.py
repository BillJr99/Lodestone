#!/usr/bin/env python3
"""Throwaway: print the failure message for one test class."""
import glob
import os
import xml.etree.ElementTree as ET

cls = os.environ.get("CLASS", "EibiRepositoryTest")
for p in glob.glob("/work/companion/app/build/test-results/testDebugUnitTest/*" + cls + ".xml"):
    root = ET.parse(p).getroot()
    for tc in root.iter("testcase"):
        for f in list(tc.iter("failure")) + list(tc.iter("error")):
            print(tc.get("name"))
            print((f.get("message") or "")[:600])
