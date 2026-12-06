"""Bake the pinned Sora wght=800 brand bitmap font (needs fontTools + Pillow; runtime needs only the bitmap pair).

Run: python starpilot/ui/assets/generate_sora_brand.py
Conventions match the original 10-glyph atlas: 200 px em, baseline at y=194 in a 200 px line, each cell is the glyph's
advance wide (xoffset 0, xadvance = advance) and only as tall as its ink.
"""
from pathlib import Path
import hashlib
import io
import json

from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from PIL import Image, ImageDraw, ImageFont


DIRECTORY = Path(__file__).parent / 'fonts'
GLYPHS = ''.join(chr(c) for c in range(32, 127)) + '°·–−…'
SIZE, BASELINE, WEIGHT = 200, 194, 800
PAD, GAP = 6, 12
ATLAS = (2048, 2048)


def main():
  source = DIRECTORY / 'Sora[wght].ttf'
  instance = instantiateVariableFont(TTFont(source), {'wght': WEIGHT})
  buf = io.BytesIO()
  instance.save(buf)
  buf.seek(0)
  font = ImageFont.truetype(buf, SIZE)
  records, x, y, row_height = [], PAD, PAD, 0
  for char in GLYPHS:
    advance = round(font.getlength(char))
    if char == ' ':
      top, bottom = BASELINE, BASELINE + 1
    else:
      left, top, right, bottom = font.getbbox(char, anchor='ls')
      top, bottom = BASELINE + top, BASELINE + bottom
    height = max(1, bottom - top)
    if x + advance + PAD > ATLAS[0]:
      x, y, row_height = PAD, y + row_height + GAP, 0
    records.append((char, x, y, advance, height, top))
    x, row_height = x + advance + GAP, max(row_height, height)
  assert y + row_height + PAD <= ATLAS[1], 'atlas too small'
  atlas = Image.new('RGBA', ATLAS, (255, 255, 255, 0))
  for char, x, y, advance, height, top in records:
    mask = Image.new('L', (advance, height))
    ImageDraw.Draw(mask).text((0, BASELINE - top), char, font=font, anchor='ls', fill=255)
    glyph = Image.new('RGBA', mask.size, 'white')
    glyph.putalpha(mask)
    atlas.paste(glyph, (x, y))
  atlas.save(DIRECTORY / 'Sora-800.png', optimize=True)
  lines = ['info face="Sora-800" size=-200 bold=1 italic=0 charset="" unicode=1 stretchH=100 smooth=1 aa=1 padding=0,0,0,0 spacing=0,0 outline=0',
           f'common lineHeight=200 base=200 scaleW={ATLAS[0]} scaleH={ATLAS[1]} pages=1 packed=0 alphaChnl=0 redChnl=4 greenChnl=4 blueChnl=4',
           'page id=0 file="Sora-800.png"', f'chars count={len(records)}']
  lines.extend(f'char id={ord(char)} x={x} y={y} width={advance} height={height} xoffset=0 yoffset={top} xadvance={advance} page=0 chnl=15'
               for char, x, y, advance, height, top in records)
  (DIRECTORY / 'Sora-800.fnt').write_text('\n'.join(lines) + '\n')

  def record(path):
    data = path.read_bytes()
    return {'file': path.name, 'bytes': len(data), 'sha256': hashlib.sha256(data).hexdigest()}
  manifest_path = DIRECTORY.parents[1] / "sora-brand-font.json"
  manifest = json.loads(manifest_path.read_text())
  manifest['files'] = [record(DIRECTORY / name) for name in ('Sora-800.fnt', 'Sora-800.png')]
  manifest_path.write_text(json.dumps(manifest, indent=2) + '\n')


if __name__ == '__main__':
  main()
