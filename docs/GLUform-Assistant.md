# GLUform Assistant for Android

This source update targets the F3D branch at `6935ad8a39aee357fee297baf0f6caa87787d4a3`. It adapts the direct API workflow in the [SolidCraft agent chat guide](https://docs.solidcraft.io/guide/agent-chat.html). The Android and native changes need a build and device testing before use.

## Connect a model

1. Tap **AI** and open **Settings**. The sheet appears below the canvas on a phone or alongside it on a wide display.
2. Choose the API format supported by your provider. Enter the full HTTPS endpoint and the model ID. Replace the example URL before entering the key if you use another host. The provider may bill you for API calls.
3. Enter a personal API key if required. **Remember on this device** is optional. Settings are encrypted with a key managed by Android Keystore in app-private storage excluded from backup. With the option off, the connection lasts for this session. **Forget** removes saved credentials. Changing the endpoint clears the key field.
4. Tap **Use provider**. No connection test runs at startup or when configuring a provider. The first request happens on **Send**. The phone talks to your provider directly. No nearby PC or GLUform server is required.

| API format | Example full endpoint | Key header |
| --- | --- | --- |
| Chat Completions | `https://api.openai.com/v1/chat/completions` | Authorization, Bearer |
| Responses | `https://api.openai.com/v1/responses` | Authorization, Bearer |
| Anthropic Messages | `https://api.anthropic.com/v1/messages` | x-api-key |

Use a model with native tool calling for edits. Use a vision-capable model for pictures. Other compatible hosts may use a different path. URLs containing credentials, query strings or fragments and HTTP redirects are rejected. Provider-specific adapters, desktop coding agents, arbitrary commands, shell access and file tools are outside this version.

## Work on a part

1. Open a design, finish any open sketch or tool, and tap **AI**. Pick **Face**, **Body**, **Edge** or **Auto**, then tap the model. Choose **Clear** to start a new selection.
2. For a face try “Raise this face by 2 mm”. For a body try “Make a copy 40 mm along X”. For a new design try “Make a 40 × 30 × 5 mm box centered at the origin”.
3. Check the numbered picks and sharing controls before **Send**. **Read only** omits the editing tool and rejects returned tool calls. **Stop** cancels local processing of a request. An already sent request may still be processed or billed by the provider.
4. Review the operations and dimensions generated locally from the proposal. **Preview** computes a disposable model. Rotate, pan, pinch to zoom or double tap to fit. **Decline** leaves the design alone. **Apply** evaluates the approved steps together and commits only if every step succeeds. A changed design or selection invalidates a pending edit.
5. Use **Undo** to revert an approved group in one action. After a later edit, use the normal design history. Save imported Fusion geometry as a new `.sc` design. The source `.f3d` stays untouched.

A message can create boxes, cylinders and spheres, press or pull faces, move, copy or scale bodies, and fillet or chamfer edges. A request can contain up to eight picks and six changes, with one change per existing body. The model cannot invent a body identifier. All dimensions use millimeters. The full Fusion feature timeline is unavailable.

## Data sent on Send

| Control | Shared data |
| --- | --- |
| Prompt | Your request, current model ID, system instructions and tool definitions when editing is enabled |
| Chat history, initially on | Up to six recent text exchanges and edit outcomes. Previous images are excluded. Text can contain details from earlier attachments. |
| Picks, initially on | Numbered selections, mesh sizes and applicable hit points and normals. Internal body names remain local. |
| Dimensions, initially off | Visible scene bounds, counts and bounds of any shared bodies. Mesh estimates can differ from exact geometry. |
| View, initially off | A JPEG of the CAD surface for this turn |
| Photo, initially empty | A selected PNG, JPEG or WebP of up to 16 MiB, resized and re-encoded as JPEG |

The original CAD file, native command log and file paths are excluded from automatically generated context. Review anything you type or attach. Provider retention and billing depend on that service. The chat keeps up to 48 entries in memory and clears on a new document, a connection change or **New chat**. Hiding the panel keeps the conversation and any pending review.

## Verification after the build hold

- Run the Android JVM suite including `AssistantTest` and `FusionInputTest`, the native library tests and the Fusion integration suite. Use the fixtures in [GLUform-F3D.md](GLUform-F3D.md).
- On the Fold, test both displays, rotation, the keyboard, chat visibility, preview dismissal and cancellation during a request. Verify provider changes and the optional saved-key round trip without logging secrets.
- Start with a disposable part. Verify a text-only request, one proposed edit, a declined edit and a complete undo. Change picks while a request is pending. Confirm the stale proposal cannot apply. Test timeout, denied access, malformed output and loss of connectivity.
- For real designs over 100 MB, check device memory at import and preview, body count, accessible Move / Copy fields, a face pull, Save As, autosave recovery and reopening with the original archive removed. A temporary preview may use substantial additional memory.
