import json
import subprocess
import unittest
from unittest.mock import patch

from laptop import claude_adapter as adapter


class AdapterTest(unittest.TestCase):
    messages = [{"role": "user", "content": "Open Clock"}]

    @patch.object(adapter.subprocess, "run")
    def test_codex_returns_only_the_completed_turn(self, run):
        events = [
            {"type": "item.completed", "item": {"type": "agent_message", "text": "Working"}},
            {"type": "item.completed", "item": {"type": "agent_message", "text": '{"open":"Clock"}'}},
            {"type": "turn.completed", "usage": {"input_tokens": 10, "output_tokens": 5}},
        ]
        run.return_value = subprocess.CompletedProcess([], 0, "\n".join(map(json.dumps, events)))
        response = adapter.run_codex(self.messages)
        self.assertEqual(response["usage"]["total_tokens"], 15)
        self.assertEqual(response["choices"][0]["message"]["content"], '{"open":"Clock"}')
        args = run.call_args.args[0]
        self.assertIn("--ephemeral", args)
        self.assertIn("read-only", args)
        self.assertIn("shell_tool", args)
        self.assertNotIn("Open Clock", args)
        self.assertIn("Open Clock", run.call_args.kwargs["input"])

    @patch.object(adapter.subprocess, "run")
    def test_failed_partial_turn_is_not_an_action(self, run):
        run.return_value = subprocess.CompletedProcess([], 1, '{"type":"turn.failed"}')
        with self.assertRaises(RuntimeError):
            adapter.run_codex(self.messages)
        run.side_effect = subprocess.TimeoutExpired([], 1)
        with self.assertRaises(TimeoutError):
            adapter.run_codex(self.messages)

    @patch.object(adapter.subprocess, "run")
    def test_no_images_to_text_only_backend(self, run):
        with self.assertRaises(ValueError):
            adapter.run_codex([{"role": "user", "content": [{"type": "image_url"}]}])
        run.assert_not_called()
