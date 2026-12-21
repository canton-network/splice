#!/usr/bin/env python

# Copyright © Splice contributors

import sys
import os
import jwt
import time

if (len(sys.argv) != 2):
    print("Usage: get-token.py <username>")
    sys.exit(1)

username = sys.argv[1]
audience = os.environ.get('VALIDATOR_AUTH_AUDIENCE', 'https://validator.example.com')

iat=int(time.time())
code = jwt.encode({'iat':iat,'aud':audience,'sub':username}, 'unsafe', algorithm='HS256')

print(code)
