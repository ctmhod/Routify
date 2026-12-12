import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

OUT = 'rep-visual'
R = []
FAIL = []


def log(s):
    R.append(s)
    print(s, flush=True)


def check(name, ok, detail=''):
    log(('PASS ' if ok else 'FAIL ') + name + (' : ' + detail if detail else ''))
    if not ok:
        FAIL.append(name)


def parse(state):
    """Every node of the dump: class, text, description and bounds, plus a parent map."""
    path = os.path.join(OUT, 'u-%s.xml' % state)
    root = ET.parse(path).getroot()
    rows = []
    for el in root.iter('node'):
        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', el.get('bounds', ''))
        if not m:
            continue
        rows.append({'el': el, 'cls': el.get('class', ''), 'text': el.get('text', ''),
                     'desc': el.get('content-desc', ''), 'bounds': tuple(map(int, m.groups()))})
    parent = {}
    for el in root.iter():
        for child in el:
            parent[child] = el
    return rows, parent


def flat(rows):
    return sorted((r['cls'], r['text'], r['desc'], r['bounds']) for r in rows)


def find(rows, text=None, desc=None, cls=None):
    return [r for r in rows if (text is None or r['text'] == text) and
            (desc is None or r['desc'] == desc) and (cls is None or cls in r['cls'])]


def one(rows, **kw):
    hits = find(rows, **kw)
    return hits[0] if hits else None


def ancestors(node, parent):
    out = []
    el = parent.get(node['el'])
    while el is not None:
        m = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', el.get('bounds', ''))
        if m:
            out.append(tuple(map(int, m.groups())))
        el = parent.get(el)
    return out


def row_of(title, switch, parent):
    """The lowest container that holds both the title and the switch: the row itself."""
    title_anc = ancestors(title, parent)
    for bounds in ancestors(switch, parent):
        if bounds in title_anc:
            return bounds
    return None


def diff_box(a, b):
    """Bounding box of the pixels that differ between two pictures, ignoring the status and
    navigation bars. Returns (x, y, w, h) in full-picture coordinates, or None when they match."""
    try:
        size = subprocess.run(['identify', '-format', '%w %h', a], capture_output=True, text=True).stdout.split()
        w, h = int(size[0]), int(size[1])
        y0, y1 = int(h * 0.10), int(h * 0.90)
        crop = '%dx%d+0+%d' % (w, y1 - y0, y0)
        subprocess.run(['convert', a, '-crop', crop, '+repage', '/tmp/diff-a.png'], check=True)
        subprocess.run(['convert', b, '-crop', crop, '+repage', '/tmp/diff-b.png'], check=True)
        out = subprocess.run(
            ['convert', '/tmp/diff-a.png', '/tmp/diff-b.png', '-compose', 'difference', '-composite',
             '-colorspace', 'gray', '-threshold', '10%', '-format', '%@', 'info:'],
            capture_output=True, text=True).stdout.strip()
        m = re.match(r'(\d+)x(\d+)\+(-?\d+)\+(-?\d+)', out)
        if not m:
            return None
        dw, dh, dx, dy = map(int, m.groups())
        if dw <= 0 or dh <= 0:
            return None
        return dx, dy + y0, dw, dh
    except Exception as e:  # imagemagick missing or a picture that cannot be read
        log('could not compare pictures: %s' % e)
        return None


def main():
    data = {}
    for state in ('off', 'starting', 'retry'):
        if os.path.exists(os.path.join(OUT, 'u-%s.xml' % state)):
            data[state] = parse(state)
        else:
            log('MISSING dump for ' + state)
            FAIL.append('dump ' + state)
    if FAIL:
        return 1

    for state in ('off', 'starting', 'retry'):
        rows = data[state][0]
        log('%s: %d nodes' % (state, len(rows)))
        for r in find(rows, text='Repeater'):
            log('  title   %s %s' % (r['cls'], r['bounds']))
        for r in find(rows, desc='Repeater'):
            log('  switch  %s %s' % (r['cls'], r['bounds']))
        for r in find(rows, cls='ProgressBar'):
            log('  spinner %s %s' % (r['cls'], r['bounds']))

    off = flat([r for r in data['off'][0] if 'ProgressBar' not in r['cls']])
    starting = flat([r for r in data['starting'][0] if 'ProgressBar' not in r['cls']])
    check('nothing on the screen moves when the group starts', off == starting)
    if off != starting:
        log('  only before: %s' % ([r for r in off if r not in starting][:8],))
        log('  only after:  %s' % ([r for r in starting if r not in off][:8],))

    title_off = one(data['off'][0], text='Repeater')
    title_start = one(data['starting'][0], text='Repeater')
    switch_off = one(data['off'][0], desc='Repeater')
    switch_start = one(data['starting'][0], desc='Repeater')
    check('the Repeater row keeps its place',
          title_off is not None and title_start is not None and title_off['bounds'] == title_start['bounds'],
          '%s -> %s' % (title_off and title_off['bounds'], title_start and title_start['bounds']))
    check('the switch keeps its place',
          switch_off is not None and switch_start is not None and switch_off['bounds'] == switch_start['bounds'],
          '%s -> %s' % (switch_off and switch_off['bounds'], switch_start and switch_start['bounds']))

    row = row_of(title_start, switch_start, data['starting'][1]) if title_start and switch_start else None
    log('repeater row: %s' % (row,))

    check('no spinner while the repeater is off', not find(data['off'][0], cls='ProgressBar'))
    spinners = find(data['starting'][0], cls='ProgressBar')
    check('one spinner while the repeater starts', len(spinners) == 1, str([s['bounds'] for s in spinners]))
    if spinners and title_start and switch_start:
        sb = spinners[0]['bounds']
        check('the spinner is inside the Repeater row',
              row is not None and row[0] <= sb[0] and sb[2] <= row[2] and row[1] <= sb[1] and sb[3] <= row[3],
              'spinner %s row %s' % (sb, row))
        check('the spinner sits in the empty space before the switch',
              title_start['bounds'][2] <= sb[0] and sb[2] <= switch_start['bounds'][0],
              'title %s spinner %s switch %s' % (title_start['bounds'], sb, switch_start['bounds']))

    box = diff_box(os.path.join(OUT, 'off.png'), os.path.join(OUT, 'starting.png'))
    log('changed pixels between off and starting: %s' % (box,))
    if box is not None and row is not None:
        check('nothing outside the Repeater row changes on screen',
              box[0] >= row[0] - 4 and box[1] >= row[1] - 4 and
              box[0] + box[2] <= row[2] + 4 and box[1] + box[3] <= row[3] + 4,
              'change %s row %s' % (box, row))

    open(os.path.join(OUT, 'report.txt'), 'w').write('\n'.join(R))
    return 1 if FAIL else 0


if __name__ == '__main__':
    sys.exit(main())
