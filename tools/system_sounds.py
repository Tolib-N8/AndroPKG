#!/usr/bin/env python3
"""Android's system sounds, made here (sums of decaying sine waves): ringtones, notifications, alarms and
the camera's clicks, as 16-bit mono WAV files.

    tools/system_sounds.py <out>/system/media/audio

RingtoneManager finds the first three through MediaStore's "internal" volume (MediaStoreProvider.java), the
name being the title; the first of each folder is the default. MediaActionSound opens the ui ones by their
paths, which end in .ogg whatever is inside.
"""
import array, math, os, random, sys, wave

RATE = 22050
BELL = ((1, 1.0, 1.0), (2.76, .45, .55), (5.4, .2, .3), (8.9, .08, .2))   # partial, level, how long it lasts
BAR = ((1, 1.0, 1.0), (3.93, .3, .3), (9.2, .08, .12))
FLUTE = ((1, 1.0, 1.0), (2, .25, 1.0), (3, .08, 1.0))


def note(name):
    """'A4' -> 440"""
    step = {'C': -9, 'D': -7, 'E': -5, 'F': -4, 'G': -2, 'A': 0, 'B': 2}[name[0]] + name.count('#')
    return 440 * 2 ** ((int(name[-1]) - 4) + step / 12)


class Sound:
    def __init__(self, seconds):
        self.data = [0.0] * int(seconds * RATE)

    def strike(self, at, pitch, decay, level=.5, voice=BELL):
        """A tone that starts at once and dies away (to a tenth in `decay` seconds); what is left at the end goes on at the start."""
        size, start = len(self.data), int(at * RATE)
        for partial, strength, lasts in voice:
            f = 2 * math.pi * pitch * partial / RATE
            if pitch * partial > RATE * .45:
                continue
            fall = math.log(10) / (decay * lasts * RATE)
            for i in range(min(size, int(3 * decay * lasts * RATE))):
                self.data[(start + i) % size] += level * strength * min(1, i / 40) * math.exp(-fall * i) * math.sin(f * i)

    def hold(self, at, pitch, length, level=.5, voice=FLUTE):
        """A tone that keeps its loudness."""
        start, size = int(at * RATE), int(length * RATE)
        for i in range(size):
            edge = min(1, i / 200, (size - i) / 400)
            if start + i < len(self.data):
                self.data[start + i] += level * edge * sum(
                    s * math.sin(2 * math.pi * pitch * p * i / RATE) for p, s, _ in voice)

    def hiss(self, at, length, level, pitch):
        """A click: noise around a pitch."""
        rnd, a, b = random.Random(int(pitch)), 0.0, 0.0
        c = 2 * math.cos(2 * math.pi * pitch / RATE) * .93
        for i in range(int(length * RATE)):
            a, b = rnd.uniform(-1, 1) + c * a - .93 * .93 * b, a
            self.data[int(at * RATE) + i] += level * .12 * a * math.exp(-5 * i / (length * RATE))

    def write(self, path, peak):
        top = max(abs(x) for x in self.data) or 1
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with wave.open(path, 'wb') as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(RATE)
            samples = array.array('h', (round(x / top * peak * 32767) for x in self.data))
            if sys.byteorder == 'big':
                samples.byteswap()
            w.writeframes(samples.tobytes())


def melody(notes, beat, decay, voice, rest=0):
    """Notes a beat apart ('-': a pause), which go round without a gap."""
    s = Sound((len(notes) + rest) * beat)
    for i, n in enumerate(notes):
        for one in n.split('+'):
            if one != '-':
                s.strike(i * beat, note(one), decay, voice=voice)
    return s


def main(out):
    ring = os.path.join(out, 'ringtones')
    melody('A4 E5 A5 B5 C6 B5 A5 E5 F4 C5 F5 G5 A5 G5 F5 C5'.split(), .2, .9, BELL).write(ring + '/Chimes.wav', .7)
    melody('C5 E5 G5 E5 C5 - G4 - D5 F5 A5 F5 D5 - A4 -'.split(), .16, .35, BAR, rest=4).write(ring + '/Wooden bars.wav', .7)
    phone = Sound(3)
    for i in range(24):
        phone.strike(i * .05, 1180 if i % 2 else 1480, .12, voice=BAR)
    phone.write(ring + '/Old phone.wav', .6)

    tell = os.path.join(out, 'notifications')
    ding = Sound(1.2)
    ding.strike(0, note('E6'), .5)
    ding.strike(.11, note('A6'), .7)
    ding.data[-2000:] = [x * (2000 - i) / 2000 for i, x in enumerate(ding.data[-2000:])]
    ding.write(tell + '/Ding.wav', .6)
    drop = Sound(.5)
    for i in range(int(.12 * RATE)):  # a pitch that rises
        t = i / RATE
        drop.data[i] = math.sin(2 * math.pi * (500 * t + 5200 * t * t)) * math.sin(math.pi * i / (.12 * RATE))
    drop.write(tell + '/Drop.wav', .6)
    knock = Sound(.6)
    for at, pitch in (0, 'G4'), (.13, 'D5'):
        knock.strike(at, note(pitch), .18, voice=BAR)
    knock.write(tell + '/Two bars.wav', .6)

    wake = os.path.join(out, 'alarms')
    beeps = Sound(1)
    for i in range(4):
        beeps.hold(i * .125, 1960, .07)
    beeps.write(wake + '/Beeps.wav', .7)
    melody('G5 B5 D6 G6 - D6 G6 - G5 B5 D6 G6 - - - -'.split(), .18, .6, BELL).write(wake + '/Morning bells.wav', .7)

    ui = os.path.join(out, 'ui')
    click = Sound(.16)
    click.hiss(0, .03, 1, 3200)
    click.hiss(.07, .05, .8, 2300)
    click.write(ui + '/camera_click.ogg', .7)
    focus = Sound(.2)
    focus.hold(0, 2400, .05)
    focus.hold(.09, 2400, .05)
    focus.write(ui + '/camera_focus.ogg', .4)
    for name, pitches in ('VideoRecord', 'E5 A5'), ('VideoStop', 'A5 E5'):
        s = Sound(.4)
        for i, p in enumerate(pitches.split()):
            s.strike(i * .1, note(p), .15, voice=BAR)
        s.write(ui + '/' + name + '.ogg', .5)


if __name__ == '__main__':
    main(sys.argv[1])
