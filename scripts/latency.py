"""Summarize Orbit's timing markers without printing conversation content.

adb exec-out run-as com.hisbaan.orbit cat files/eventlog.txt | python3 scripts/latency.py
"""
import re
import statistics
import sys
from collections import defaultdict

MARK = re.compile(r"^[\d:. -]+\[turn\] \+(\d+)ms Timing (\w+)(.*)$")


def exchanges(lines):
    turn = None
    for line in lines:
        match = MARK.match(line)
        if not match:
            continue
        elapsed, name, fields = match.groups()
        if name == "trigger":
            if turn:
                yield turn
            turn = defaultdict(list)
        if turn is None:
            continue
        if name == "exchange" and turn["exchange"]:
            yield turn
            turn = defaultdict(list)
        turn[name].append((int(elapsed), dict(re.findall(r"(\w+)=(\w+)", fields))))
    if turn:
        yield turn


def durations(turn):
    def interval(label, start, end):
        if turn[start] and turn[end]:
            ms = turn[end][0][0] - turn[start][0 if start == "speech_start" else -1][0]
            if ms >= 0:
                yield label, ms

    if turn["trigger"] and turn["playback_start"]:
        yield "Trigger to TTS start", turn["playback_start"][0][0]
    if turn["trigger"] and turn["recognizer_ready"]:
        yield "Trigger to recognizer ready", turn["recognizer_ready"][0][0]
    if turn["speech_start"]:
        yield from interval("Speech onset to first partial", "speech_start", "first_partial")
    yield from interval("End of speech to input close", "speech_end", "input_closed")
    yield from interval("Input close to transcript", "input_closed", "recognition_done")
    yield from interval("Transcript to first sentence", "recognition_done", "sentence_ready")
    yield from interval("Sentence to TTS start", "sentence_ready", "playback_start")
    yield from interval("End of speech to TTS start", "speech_end", "playback_start")
    for name, label in (("first_text", "Request to first text"), ("model_done", "Full model call"), ("tool_done", "Tool execution")):
        for _, fields in turn[name]:
            yield label, int(fields["ms"])


if __name__ == "__main__":
    groups = defaultdict(lambda: defaultdict(list))
    for turn in exchanges(sys.stdin):
        if turn["playback_start"]:
            mode = turn["trigger"][0][1]["input"] if turn["trigger"] else "follow-up"
            for label, ms in durations(turn):
                groups[mode][label].append(ms)
    print("Only exchanges with TTS starts. Model and tool samples are per call and overlap turn timings.")
    for mode, samples in groups.items():
        print(mode)
        for label, values in samples.items():
            print(f"{label:32} median {statistics.median(values):6.0f} ms   n={len(values)}")
