# PushSwirl Export Format Documentation

This documentation outlines the JSON structure used by the PushSwirl application for exporting and importing session data.

---

## File Overview
The export file is a **UTF-8 encoded JSON** file. It contains metadata about the export event and a list of all recorded sessions, including detailed breakdown of phases, timing, and optional measurements.

---

## Data Schema

### Root Object (`ExportData`) 
| Key | Type | Description |
| :--- | :--- | :--- |
| `exportDate` | String | ISO 8601 timestamp of when the export was created. |
| `appVersion` | String | The version of the PushSwirl app used to create the export. |
| `day0Date` | String? | *Optional.* ISO 8601 timestamp of the Day 0 start date. Absent when no start date is set. Restored on import when present; absent in exports from older app versions. |
| `tags` | Array? | *Optional.* List of Tag objects defining all tags used in this export. Sessions reference tags by UUID via their `tagIds` field. Absent in exports from older app versions. |
| `sizes` | Array? | *Optional.* List of Size objects defining the user's custom phase sizes, in phase order. Phases reference them by UUID via their `size` field. Absent when there are no custom sizes and in exports from older app versions. |
| `sessions` | Array | A list of Session objects. |

### Session Object (`SessionExport`) 
| Key | Type | Description |
| :--- | :--- | :--- |
| `id` | String | A unique UUID identifying the session. |
| `timestamp` | String | ISO 8601 timestamp (`yyyy-MM-dd'T'HH:mm:ssXXX`) of when the session occurred (its end time, or the time it was last checkpointed if interrupted before completion). |
| `totalSeconds` | Long | The cumulative duration of the entire session in seconds. |
| `phases` | Array | A list of Phase objects completed during this session. |
| `tagIds` | Array? | *Optional.* List of Tag UUIDs applied to this session. Absent when no tags are assigned. |
| `note` | String? | *Optional.* Free-form note for this session. Absent when empty. |
| `startTimestamp` | String? | *Optional.* ISO 8601 timestamp of when the session started. Absent in exports from app versions before this field existed. |

### Phase Object (`PhaseData`) 
| Key | Type | Description |
| :--- | :--- | :--- |
| `size` | String | The size: one of the standard sizes `SMALL`, `MEDIUM`, `LARGE`, `XL`, or the UUID of a custom size defined in `sizes`. |
| `ttdSeconds` | Long | "TTD": Seconds taken before the dilation timer started. |
| `dilationMinutes` | Integer | The planned duration for this phase in minutes. Any positive whole number; app versions up to 1.15 only ever produced 5, 10, 15 or 30. |
| `earlyFinishSecondsRemaining` | Integer? | *Optional.* If the phase was ended early, the number of seconds remaining on the clock. |
| `depthCm` | Float? | *Optional.* The recorded depth measurement in centimeters. Always cm, regardless of the app's depth-unit display setting. |
| `pauseSeconds` | Integer? | *Optional.* Length of the rest ("Break") inserted after each push/swirl switch during this phase, in seconds. Absent when breaks were disabled or for older records. |

### Tag Object (`TagExport`)
| Key | Type | Description |
| :--- | :--- | :--- |
| `id` | String | UUID identifying the tag. |
| `name` | String | Display name of the tag. |
| `color` | String | Color of the tag. One of: `RED`, `ORANGE`, `GREEN`, `BLUE`. |

### Size Object (`SizeExport`)
| Key | Type | Description |
| :--- | :--- | :--- |
| `id` | String | UUID identifying the custom size. Never changes, so it matches across renames and between devices. |
| `name` | String | Display name of the size. |
| `color` | String | Color of the size in statistics. One of: `RED`, `PINK`, `DEEP_PURPLE`, `INDIGO`, `TEAL`, `LIME`, `GOLD`, `DEEP_ORANGE`, `BROWN`, `BLUE_GREY`. |

---

## Phase Durations

Phase durations are plain minute counts everywhere in the format: `dilationMinutes` on a phase, and the equivalent `small` / `medium` / `large` / `xl` fields of the session configuration the app stores on the device. `0` means the phase is skipped and is not part of the session.

Before version 1.16 the session configuration held a fixed enumeration instead, serialized as the strings `"SKIP"`, `"FIVE"`, `"TEN"`, `"FIFTEEN"` and `"THIRTY"`. That enumeration is gone; durations are now written as integers and are no longer restricted to those five values. Locally stored data written by earlier versions is still readable: when one of those fields is a string, it is mapped to its minute count (`"SKIP"` → `0`, `"FIVE"` → `5`, `"TEN"` → `10`, `"FIFTEEN"` → `15`, `"THIRTY"` → `30`), and any unrecognized string is read as `0`. Nothing is ever written back in the string form.

The session configuration itself is not part of the export file — on import it is reconstructed from the `dilationMinutes` of the exported phases — so export files are unaffected by this change and older exports import unchanged.

---

## Backward Compatibility

All optional fields (`day0Date`, `tags`, `sizes`, `tagIds`, `note`, `pauseSeconds`, `startTimestamp`) are absent from exports created by older versions of the app. The app handles missing fields gracefully on import:
- Missing `tags` / `tagIds` / `note`: sessions are imported with no tags and a blank note.
- Missing `pauseSeconds`: phase is imported as having no break configured.
- Missing `startTimestamp`: the app derives an approximate start time by subtracting `totalSeconds` from `timestamp`.
- Exports from newer app versions imported by older versions: unknown fields are silently ignored by the JSON parser.
- `dilationMinutes` outside the old 5/10/15/30 set: importable by any version, but versions before 1.16 could not reconstruct a matching session configuration from it and treated such a phase as skipped.

On import, any tag from the `tags` array whose UUID does not already exist locally is added to the local tag list.

Custom sizes are merged the same way: a size from the `sizes` array whose UUID is not known locally is added after the existing custom sizes; a size that already exists locally keeps its local name and color. A phase whose `size` is neither a standard size nor defined anywhere gets a placeholder custom size named "Imported size", which can be renamed in Settings → Sizes. An unknown `color` is read as `BLUE_GREY`.

Exports that contain custom sizes cannot be fully read by app versions before 1.19: those versions do not know the custom size UUIDs in a phase's `size` field.

---

## Example Export
```json
{
  "exportDate": "2026-02-07T09:21:48+01:00",
  "appVersion": "1.12",
  "day0Date": "2026-01-01T00:00:00+01:00",
  "tags": [
    {
      "id": "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
      "name": "Good",
      "color": "GREEN"
    },
    {
      "id": "b2c3d4e5-f6a7-8901-bcde-f12345678901",
      "name": "Pain",
      "color": "RED"
    }
  ],
  "sessions": [
    {
      "id": "550e8400-e29b-41d4-a716-446655440000",
      "timestamp": "2026-02-06T18:30:00+01:00",
      "totalSeconds": 1545,
      "tagIds": ["a1b2c3d4-e5f6-7890-abcd-ef1234567890"],
      "note": "Felt easier today.",
      "phases": [
        {
          "size": "MEDIUM",
          "ttdSeconds": 600,
          "dilationMinutes": 15,
          "depthCm": 14.5,
          "pauseSeconds": 5
        },
        {
          "size": "LARGE",
          "ttdSeconds": 362,
          "dilationMinutes": 10,
          "earlyFinishSecondsRemaining": 120,
          "depthCm": 14.0
        }
      ]
    }
  ]
}
```
