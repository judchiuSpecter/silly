#!/usr/bin/env python3
"""Generate photos-archival.excalidraw next to this script (sketchy style).

Edit the elements below, run `python3 build_photos_archival.py`, then commit
the regenerated .excalidraw. Open it at https://excalidraw.com to view/edit.
"""
import json
import os

E = []
_n = [0]

def nid(prefix):
    _n[0] += 1
    return f"{prefix}{_n[0]}"

def shape(stype, x, y, w, h, fill, text, fs=17, stroke="#1e1e1e"):
    sid = nid("s")
    el = {"type": stype, "id": sid, "x": x, "y": y, "width": w, "height": h,
          "strokeColor": stroke, "backgroundColor": fill, "fillStyle": "solid",
          "strokeWidth": 2, "roughness": 1, "opacity": 100,
          "roundness": {"type": 3} if stype == "rectangle" else None,
          "boundElements": [{"id": f"t_{sid}", "type": "text"}]}
    if el["roundness"] is None:
        del el["roundness"]
    E.append(el)
    lines = text.split("\n")
    E.append({"type": "text", "id": f"t_{sid}",
              "x": x + 8, "y": y + h / 2 - fs * 0.65 * len(lines),
              "width": w - 16, "height": fs * 1.3 * len(lines),
              "text": text, "fontSize": fs, "fontFamily": 1,
              "strokeColor": "#1e1e1e", "textAlign": "center",
              "verticalAlign": "middle", "containerId": sid,
              "originalText": text, "autoResize": True})
    return sid

def text(x, y, s, fs=16, color="#1e1e1e"):
    tid = nid("t")
    lines = s.split("\n")
    E.append({"type": "text", "id": tid, "x": x, "y": y,
              "width": max(len(l) for l in lines) * fs * 0.52,
              "height": fs * 1.3 * len(lines),
              "text": s, "fontSize": fs, "fontFamily": 1, "strokeColor": color,
              "originalText": s, "autoResize": True})
    return tid

def arrow(x, y, points, dashed=False, color="#1e1e1e", label=None, label_xy=None, fs=16):
    aid = nid("a")
    w = max(p[0] for p in points) - min(p[0] for p in points)
    h = max(p[1] for p in points) - min(p[1] for p in points)
    el = {"type": "arrow", "id": aid, "x": x, "y": y, "width": w, "height": h,
          "points": points, "endArrowhead": "arrow", "strokeColor": color,
          "fillStyle": "solid", "strokeWidth": 2, "roughness": 1, "opacity": 100}
    if dashed:
        el["strokeStyle"] = "dashed"
    if label:
        el["boundElements"] = [{"id": f"t_{aid}", "type": "text"}]
    E.append(el)
    if label:
        lx, ly = label_xy
        E.append({"type": "text", "id": f"t_{aid}", "x": lx, "y": ly,
                  "width": len(label) * fs * 0.52, "height": fs * 1.3,
                  "text": label, "fontSize": fs, "fontFamily": 1,
                  "strokeColor": "#1e1e1e", "textAlign": "center",
                  "verticalAlign": "middle", "containerId": aid,
                  "originalText": label, "autoResize": True})
    return aid

# ---- title / watch-outs ----
text(40, 18, "Photos Archival: iCloud / Google -> MEGA -> QNAP", 28)
text(40, 58, "Desired flow: Silly drives sync - delete cloud after MEGA verify, delete MEGA after NAS verify", 18)
text(40, 84, "Silly today = judchiuSpecter/silly @ ec8aa27 (+ unpushed Dec session work). Gaps flagged below.", 16)
shape("rectangle", 1020, 14, 660, 96, "#fff3bf",
      "WATCH OUTS\nNAS = ONLY copy after Gate 2; NAS delete is permanent SFTP rm (no trash)\nGate-1 deletes: no iCloud / Google Photos API in Silly today", 16)

# ---- stage labels ----
for x, s in [(40, "1 CAPTURE"), (340, "2 CLOUD INTAKE"), (640, "3 SILLY -> MEGA"),
             (1020, "4 TRANSIT"), (1380, "5 ARCHIVE (QNAP)")]:
    text(x, 132, s, 20)

# ---- phones ----
shape("rectangle", 40, 168, 240, 108, "#a5d8ff", "iPhone\nCamera roll\n(local originals if kept)")
shape("rectangle", 40, 308, 240, 108, "#a5d8ff", "Android phone\nCamera photos\nMediaStore = Silly LOCAL")

# ---- clouds ----
shape("rectangle", 340, 168, 240, 108, "#ffd8a8", "iCloud Photos\nApple cloud (lane A)\nSilly: NO source - MISSING")
shape("rectangle", 340, 308, 240, 108, "#ffd8a8", "Google Photos\nPhone backup only (lane B)\nSilly: reads MediaStore direct*")

# ---- silly -> mega ----
shape("rectangle", 640, 193, 300, 204, "#d0bfff",
      "SILLY -> MEGA\nAndroid: LOCAL -> MEGA upload\nDesktop: folder -> MEGA upload\nPhotoHub/YYYY/MM - hash dedupe\nCopy-only today (no source delete)")
shape("rectangle", 1020, 193, 280, 204, "#c3fae8",
      "MEGA - TRANSIT ONLY\nPhotoHub/YYYY/MM/\nSilly MEGA source: EXISTS\nDates: photohub-dates.json\n(in Dec session, NOT on GitHub)")
shape("rectangle", 1380, 193, 300, 204, "#b2f2bb",
      "QNAP NAS - ARCHIVE\nPhotoHubArchive/\n<Cloud>/YYYY/MM/DD\nSilly NAS source: EXISTS\nFile Station list + SFTP write\n~96k items already indexed")

# ---- data arrows ----
arrow(280, 222, [[0, 0], [60, 0]])
arrow(280, 362, [[0, 0], [60, 0]])
arrow(580, 222, [[0, 0], [60, 24]])
arrow(580, 362, [[0, 0], [60, -24]])
arrow(940, 295, [[0, 0], [80, 0]], label="upload", label_xy=(952, 262))
arrow(1300, 295, [[0, 0], [80, 0]], label="move: copy+verify", label_xy=(1252, 262))

# ---- gates ----
text(655, 438, "GATE 1 (cloud delete)", 18)
text(1055, 438, "GATE 2 (MEGA delete)", 18)
shape("diamond", 655, 465, 270, 165, "#fff3bf",
      "Verified in MEGA?\nYES -> delete cloud*\nNO -> keep + retry", 16)
shape("diamond", 1055, 465, 270, 165, "#fff3bf",
      "Verified on QNAP?\nYES -> delete MEGA\nNO -> keep in MEGA", 16)
arrow(790, 397, [[0, 0], [0, 68]], dashed=True)
arrow(655, 547, [[0, 0], [-195, 0], [-195, -131]], dashed=True, color="#e03131")
text(380, 572, "YES: delete iCloud/Google copy (*manual/browser today)", 16, "#e03131")
arrow(1530, 397, [[0, 0], [0, 150], [-205, 0]], dashed=True)
text(1340, 500, "verify on NAS", 16)
arrow(1190, 465, [[0, 0], [0, -68]], dashed=True, color="#e03131")
text(1205, 418, "YES: delete MEGA", 16, "#e03131")

# ---- left column notes ----
text(40, 445, "Solid = photo data\nDashed = Silly control\nRed dashed = delete", 16)
shape("rectangle", 40, 495, 240, 235, "#fff3bf",
      "SILLY TODAY\nSources: LOCAL, Drive,\nMEGA, NAS implemented\nOneDrive, Takeout: stubs\nMove: copy+SHA256+delete\nBulk archiver: dormant\nIndex is per-device", 16)
shape("rectangle", 40, 745, 240, 180, "#ffc9c9",
      "BUILD TO FIT\n1 iCloud ingest repeatable\n2 Google lane decision\n3 Gate-1 manual checklist*\n4 Resurface bulk archive\n5 NAS trash/quarantine\n6 Push Dec MEGA fixes", 16)

# ---- management strip ----
shape("rectangle", 340, 710, 1340, 210, "#d0bfff",
      "SILLY MANAGEMENT & PRUNING - Android + Linux desktop (same codebase)\n"
      "Timeline merged LOCAL+Drive+MEGA+NAS - each device keeps its OWN SQLite index\n"
      "Bulk-select: date/size/source/sync-state/name/type - Delete from any source - Move prompts destination every time\n"
      "Prune pre-upload (flag junk in cloud lane) - prune NAS only after adding quarantine (today: permanent rm)", 17)
arrow(790, 710, [[0, 0], [0, -80]], dashed=True)
arrow(1600, 710, [[0, 0], [0, -313]], dashed=True)
arrow(460, 710, [[0, 0], [0, -70]], dashed=True)
text(475, 655, "flags / quotas", 16)

# ---- footnote ----
text(340, 938, "* Google lane decided: MediaStore-direct. Silly never reads Google Photos (Drive != Photos);\n"
               "Gate-1 cloud deletes stay manual/browser. Takeout import remains a possible future bridge.", 16)

doc = {"type": "excalidraw", "version": 2, "source": "opencode-excalidraw-skill",
       "elements": E, "appState": {"viewBackgroundColor": "#ffffff"}}
out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "photos-archival.excalidraw")
with open(out, "w") as f:
    json.dump(doc, f, indent=2)
ids = [e["id"] for e in E]
assert len(ids) == len(set(ids)), "duplicate ids"
print(f"wrote {out}: {len(E)} elements, ids unique")
