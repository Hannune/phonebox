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

## Selecting a folder on the phone

The phone-files widget's "Add folder" button opens Android's folder picker. On Android 11 and above, Android refuses
to let a shared top-level folder such as `Download` itself be picked as a SAF tree; create (or pick) a subfolder
inside it instead (for example `Download/PhoneBox`) and select that.

## Files outside the selected folders

The widget's second switch, "Also allow files outside the selected folders, with my permission each time", lets
`phone_get_file` reach a path that is not inside any folder picked above. Turning it on asks Android for the
all-files permission (`MANAGE_EXTERNAL_STORAGE` on Android 11+, the ordinary storage read permission on 10 and
below); without that permission the phone refuses every outside-folder request on its own, before anyone is asked
to approve one. With the switch on and the permission granted, each individual outside-folder request still needs
a one-time approval on the computer (an Approve / Deny prompt), the same as any other agent permission request.
