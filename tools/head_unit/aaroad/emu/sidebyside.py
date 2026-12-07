#!/usr/bin/env python3
"""sidebyside.py SHOTS_DIR SCENARIO [...]: stacks the cluster area (584x215) of <scenario>_sw / _gl / _glfix into shots/<scenario>_compare.png."""
import sys, os
from PIL import Image, ImageDraw
d = sys.argv[1]
for sc in sys.argv[2:]:
  rows = []
  for tag in ('sw', 'gl', 'glfix'):
    p = os.path.join(d, '%s_%s.png' % (sc, tag))
    if os.path.exists(p):
      im = Image.open(p).convert('RGB').crop((0, 0, 584, 215))
      ImageDraw.Draw(im).text((4, 200), tag, fill=(255, 255, 0))
      rows.append(im)
  out = Image.new('RGB', (584, 218 * len(rows)), (60, 0, 0))
  for i, im in enumerate(rows):
    out.paste(im, (0, 218 * i))
  out.save(os.path.join(d, '%s_compare.png' % sc))
