# Wingfall laptop adapter

Sign in to Claude Code or Codex on this laptop. Start `python laptop/claude_adapter.py` from the repository root. The first run creates a private `laptop/.env` with an adapter token. Keep that file out of Git.

Run `tailscale serve --bg 8787` if the tailnet does not already proxy that port. Keep the adapter bound to loopback and use tailnet-only HTTPS.

On Android choose **Settings → Model → My laptop**, enter the Tailscale HTTPS address ending in `/v1`, and use the adapter token as the key. List models to see the installed options.

- `claude-code` uses Sonnet with low effort. Haiku and Opus are available as `claude-code-haiku` and `claude-code-opus`. The adapter prestarts Sonnet and Haiku and reads usage limits on real requests.
- `codex` uses the installed CLI’s default model in a fresh, read-only, ephemeral text session. It ignores user config and disables shell, apps, plugins, hooks, multi-agent features and web search. The phone disables screenshots for this model.

Tap **Use for this session**, then enable **Agent mode** for screen tasks and leave **Quick navigation** on. The adapter forwards the prompt and any enabled screen context to the chosen CLI provider. If Android restarts the app, enter the key again.

Try “Open Clock and go to the Timer tab”, “Scroll down” or “Point to Timer”. Wingfall can handle exact app launches, common navigation, unambiguous controls and explicit Google or YouTube searches locally. Other requests can use the model. Wingfall handles supported WhatsApp and SMS commands locally even without a model.

Tap the mic next to **Ask a follow-up** to continue by voice. Use **Pause → Revise** to change a task or **Ask** after it finishes.

Test the adapter without using a provider account with `python -m unittest laptop.test_claude_adapter`.

For an optional model test, run `python laptop/replay_agent.py --seed 11` from the repository root with the adapter running. This uses four real provider requests with synthetic screen rows, no phone connection and no app dispatch. Change the seed to rearrange the rows. It checks whether the model can find a list and filter, then distinguish a match in play from one at stumps. The timings cover requests to the local adapter only.
