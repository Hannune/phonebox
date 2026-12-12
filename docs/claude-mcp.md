# Claude Code MCP connection

Build and run the PhoneBox agent normally, then register its executable with Claude Code:

```sh
claude mcp add --transport stdio phonebox -- /path/to/PhoneBoxAgent --mcp
```

Replace `/path/to/PhoneBoxAgent` with the path to the built agent executable. The MCP process reads the same agent configuration as the running agent. Pass `--config /path/to/config.json` and `--port 8765` when those flags are needed for the running agent.

The server exposes these tools:

- `phone_list_files` accepts an optional `folder` string. Without it, the tool lists the selected folders. With it, the tool lists files in that folder.
- `phone_get_file` requires a `path` string returned by a file list. Text files return their contents; other files return the local saved path and metadata.
- `phone_recent_files` accepts an optional integer `count` and lists the most recently changed files in user selected folders, regardless of file type.

The MCP process only forwards requests to the agent's local HTTP listener. Keep the regular PhoneBox agent running while using the tools.
