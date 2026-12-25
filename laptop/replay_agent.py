"""Opt-in synthetic planner replay through the running laptop adapter. No phone or Android dispatch."""
import argparse
import json
import random
import re
import time
import urllib.request
from pathlib import Path

from claude_adapter import load_token

ROOT = Path(__file__).resolve().parents[1]
SOURCE = (ROOT / "src/main/kotlin/app/wingfall/AgentAction.kt").read_text(encoding="utf8")


def rules(observing):
    # Use the actual Android instructions for these tools. No images or account-specific tools.
    def section(name):
        content = SOURCE.split('private const val ' + name + ' = """', 1)[1].split('"""', 1)[0]
        return content.replace("$ANSWER_LIMIT", "480")
    navigation = re.search(r'appendLine\("(When asked to open an app and report [^"]+)"\)', SOURCE)
    return "\n".join([section("GOAL_RULES"), navigation.group(1), section("DEVICE_TOOLS"),
                      section("SCREEN_TOOLS") if observing else section("FIRST_TOOLS").split("For an unsent email")[0]])


def suggest(model, state, token):
    body = {"model": model, "messages": [
        {"role": "system", "content": rules("screen" in state)},
        {"role": "user", "content": json.dumps(state)}]}
    request = urllib.request.Request("http://127.0.0.1:8787/v1/chat/completions",
        data=json.dumps(body).encode(), headers={"Content-Type": "application/json", "Authorization": "Bearer " + token})
    class LocalOnly(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *args):
            return None
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), LocalOnly())
    with opener.open(request, timeout=65) as response:
        return json.loads(json.load(response)["choices"][0]["message"]["content"])


def replay(model, seed):
    rng = random.Random(seed)
    # A featured card alone is insufficient. The requested section is behind two tabs.
    states = [
        [("Home", "selected"), ("Matches", "tap"), ("News", "tap"), ("Featured", "read"),
         ("Gold vs Grey - finished", "read"), ("Install", "tap")],
        [("Upcoming", "selected"), ("Live", "tap"), ("Recent", "tap"), ("Green vs Pink tomorrow", "read")],
        [("Live", "selected"), ("Blue vs Red - in play", "read"), ("Gold vs Grey - stumps", "read")],
    ]
    token = load_token()
    history = []
    for index in range(4):
        state = {"goal": "Open Scoreboard and tell me which matches are in play right now"}
        if index:
            rows = list(states[index - 1])
            # Move navigation controls without breaking the order of score labels.
            rng.shuffle(rows)
            state.update(app="Scoreboard", screen=[[i, *row] for i, row in enumerate(rows, 1)], history=history)
        start = time.monotonic()
        action = suggest(model, state, token)
        print(f"turn {index + 1}: {list(action)} in {time.monotonic() - start:.2f}s", flush=True)
        if index == 0:
            if action != {"open": "Scoreboard"}:
                raise ValueError("expected an app launch with continuation")
            history.append("open Scoreboard -> opened Scoreboard")
        elif index < 3:
            # Android treats select as a tap, then checks whether selection meets the goal.
            row = action.get("tap", action.get("select")) if len(action) == 1 else None
            expected = ["Matches", "Live"][index - 1]
            if type(row) is not int or not 1 <= row <= len(rows) or rows[row - 1] != (expected, "tap"):
                raise ValueError(f"expected a tap on the current {expected} row")
            history.append("Tap " + expected + " -> screen changed")
        else:
            answer = action.get("answer", "").lower()
            if not ("blue" in answer and "red" in answer) or "tomorrow" in answer:
                raise ValueError("missing current scorecard evidence")
            if ("gold" in answer or "grey" in answer) and "stumps" not in answer:
                raise ValueError("inactive match presented as live")
            print("PASS: active match identified from synthetic rows")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", default="claude-code")
    parser.add_argument("--seed", type=int, default=11)
    args = parser.parse_args()
    replay(args.model, args.seed)
