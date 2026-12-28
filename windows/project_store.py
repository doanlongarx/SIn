"""
SIn 2-Level Project & Drawing Store for Windows PC + Google Drive Mirror + Bidirectional Android Sync.
Hierarchy:
  Project (SurveyProject: id, name, locked, createdAt, updatedAt)
    └── Drawings (FloorPlanProject: id, projectId, projectName, name, locked, ceilingHeightMm, walls, beams, measurements, updatedAt, driveFileId)

Storage layout (mirrored to both %APPDATA%/SInLaser/Projects and H:/My Drive/SIn Projects):
  _workspace_index.json
  <SafeProjectName>__<projId>/
      project.meta.json
      <SafeDrawingName>__<drawId>.sin.json
      <SafeDrawingName>__<drawId>.csv  (optional PC measurement table)
      <SafeDrawingName>.skp            (optional SketchUp model backup copy)
"""
import csv
import glob
import io
import json
import os
import re
import shutil
import threading
import time
import uuid
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_PROJECT_ID = "default-proj"
DEFAULT_PROJECT_NAME = "Dự án mặc định"


def safe_name(name: str, fallback: str = "SIn_Item", max_len: int = 56) -> str:
    cleaned = re.sub(r'[\\/:*?"<>|]+', "_", (name or "").strip())
    cleaned = re.sub(r"\s+", " ", cleaned).strip(" .")
    return cleaned[:max_len] or fallback


def now_ms() -> int:
    return int(time.time() * 1000)


class SInProjectStore:
    def __init__(self, local_root: str, gdrive_root: str):
        self.local_root = local_root
        self.gdrive_root = gdrive_root
        self._lock = threading.RLock()
        self.projects: Dict[str, Dict[str, Any]] = {}
        self.drawings: Dict[str, Dict[str, Any]] = {}
        self.deleted_projects: Dict[str, int] = {}
        self.deleted_drawings: Dict[str, int] = {}
        self.active_project_id: str = DEFAULT_PROJECT_ID
        os.makedirs(self.local_root, exist_ok=True)
        self.reload_from_disk()

    def gdrive_available(self) -> bool:
        try:
            drive_root = os.path.dirname(self.gdrive_root)
            return bool(drive_root) and os.path.isdir(drive_root)
        except Exception:
            return False

    def _active_roots(self) -> List[str]:
        roots = [self.local_root]
        if self.gdrive_available():
            try:
                os.makedirs(self.gdrive_root, exist_ok=True)
                roots.append(self.gdrive_root)
            except Exception:
                pass
        return roots

    def _project_folder_name(self, proj: Dict[str, Any]) -> str:
        return f"{safe_name(proj.get('name', DEFAULT_PROJECT_NAME), 'DuAn')}__{proj['id']}"

    def _drawing_file_name(self, drawing: Dict[str, Any]) -> str:
        return f"{safe_name(drawing.get('name', 'MatBang'), 'MatBang')}__{drawing['id']}.sin.json"

    def _ensure_default_project(self):
        if not self.projects:
            ts = now_ms()
            self.projects[DEFAULT_PROJECT_ID] = {
                "id": DEFAULT_PROJECT_ID,
                "name": DEFAULT_PROJECT_NAME,
                "locked": False,
                "createdAt": ts,
                "updatedAt": ts,
            }
        if self.active_project_id not in self.projects:
            self.active_project_id = next(iter(self.projects.keys()))

    def _ingest_index_file(self, idx_path: str):
        if not os.path.isfile(idx_path):
            return
        try:
            with open(idx_path, "r", encoding="utf-8") as f:
                data = json.load(f)
        except Exception:
            return
        for p in data.get("projects") or []:
            pid = str(p.get("id") or "").strip()
            if not pid:
                continue
            ts = int(p.get("updatedAt") or 0)
            cur = self.projects.get(pid)
            if cur is None or ts >= int(cur.get("updatedAt") or 0):
                self.projects[pid] = {
                    "id": pid,
                    "name": str(p.get("name") or DEFAULT_PROJECT_NAME),
                    "locked": bool(p.get("locked", False)),
                    "createdAt": int(p.get("createdAt") or ts or now_ms()),
                    "updatedAt": ts or now_ms(),
                }
        for k, v in (data.get("deletedProjects") or {}).items():
            iv = int(v or 0)
            if iv > self.deleted_projects.get(k, 0):
                self.deleted_projects[k] = iv
        for k, v in (data.get("deletedDrawings") or {}).items():
            iv = int(v or 0)
            if iv > self.deleted_drawings.get(k, 0):
                self.deleted_drawings[k] = iv
        ap = str(data.get("activeProjectId") or "").strip()
        if ap:
            self.active_project_id = ap

    def _ingest_drawing_json(self, path: str, folder_proj_id: Optional[str] = None):
        try:
            with open(path, "r", encoding="utf-8") as f:
                raw = json.load(f)
            if not isinstance(raw, dict):
                return
        except Exception:
            return
        did = str(raw.get("id") or "").strip()
        if not did:
            stem = os.path.basename(path).replace(".sin.json", "").replace(".json", "")
            did = stem[-12:] if len(stem) >= 6 else uuid.uuid4().hex[:12]
            raw["id"] = did
        pid = str(raw.get("projectId") or folder_proj_id or DEFAULT_PROJECT_ID).strip() or DEFAULT_PROJECT_ID
        pname = str(raw.get("projectName") or "").strip()
        ts = int(raw.get("updatedAt") or int(os.path.getmtime(path) * 1000))
        raw["projectId"] = pid
        raw["updatedAt"] = ts
        raw["locked"] = bool(raw.get("locked", False))
        raw.setdefault("name", "Mặt bằng SIn")
        raw.setdefault("ceilingHeightMm", 3000)
        raw.setdefault("walls", [])
        raw.setdefault("beams", [])
        raw.setdefault("measurements", [])
        raw.setdefault("driveFileId", "")

        if pid not in self.projects:
            self.projects[pid] = {
                "id": pid,
                "name": pname or (DEFAULT_PROJECT_NAME if pid == DEFAULT_PROJECT_ID else f"Dự án {pid[:6]}"),
                "locked": bool(raw.get("projectLocked", False)),
                "createdAt": ts,
                "updatedAt": ts,
            }
        elif pname and self.projects[pid]["name"].startswith("Dự án ") and pid != DEFAULT_PROJECT_ID:
            self.projects[pid]["name"] = pname
        raw["projectName"] = self.projects[pid]["name"]

        cur = self.drawings.get(did)
        if cur is None or ts >= int(cur.get("updatedAt") or 0):
            self.drawings[did] = raw

    def reload_from_disk(self):
        """Scans both Local PC Projects folder and Google Drive SIn Projects mirror."""
        with self._lock:
            self.projects.clear()
            self.drawings.clear()
            self.deleted_projects.clear()
            self.deleted_drawings.clear()

            roots = self._active_roots()
            for root in roots:
                self._ingest_index_file(os.path.join(root, "_workspace_index.json"))

            for root in roots:
                if not os.path.isdir(root):
                    continue
                try:
                    entries = os.listdir(root)
                except Exception:
                    continue
                for entry in entries:
                    full = os.path.join(root, entry)
                    if os.path.isdir(full):
                        meta_path = os.path.join(full, "project.meta.json")
                        folder_pid = None
                        if os.path.isfile(meta_path):
                            try:
                                with open(meta_path, "r", encoding="utf-8") as mf:
                                    mp = json.load(mf)
                                folder_pid = str(mp.get("id") or "").strip()
                                if folder_pid:
                                    ts = int(mp.get("updatedAt") or int(os.path.getmtime(meta_path) * 1000))
                                    cur = self.projects.get(folder_pid)
                                    if cur is None or ts >= int(cur.get("updatedAt") or 0):
                                        self.projects[folder_pid] = {
                                            "id": folder_pid,
                                            "name": str(mp.get("name") or entry),
                                            "locked": bool(mp.get("locked", False)),
                                            "createdAt": int(mp.get("createdAt") or ts),
                                            "updatedAt": ts,
                                        }
                            except Exception:
                                pass
                        if not folder_pid and "__" in entry:
                            folder_pid = entry.rsplit("__", 1)[-1].strip()
                        try:
                            for fn in os.listdir(full):
                                if fn.endswith(".sin.json"):
                                    self._ingest_drawing_json(os.path.join(full, fn), folder_proj_id=folder_pid)
                        except Exception:
                            pass
                    elif entry.endswith(".sin.json"):
                        # Legacy flat .sin.json (or uploaded directly via Apps Script)
                        self._ingest_drawing_json(full, folder_proj_id=None)

            # Respect tombstones ONLY for unlocked items whose deletion is newer than updatedAt
            for did, del_ts in list(self.deleted_drawings.items()):
                d = self.drawings.get(did)
                if d and not d.get("locked") and del_ts > int(d.get("updatedAt") or 0):
                    p = self.projects.get(d.get("projectId", ""))
                    if not (p and p.get("locked")):
                        self.drawings.pop(did, None)
            for pid, del_ts in list(self.deleted_projects.items()):
                p = self.projects.get(pid)
                if p and not p.get("locked") and del_ts > int(p.get("updatedAt") or 0):
                    has_locked_child = any(
                        d.get("projectId") == pid and d.get("locked") for d in self.drawings.values()
                    )
                    if not has_locked_child:
                        self.projects.pop(pid, None)
                        for did in [k for k, v in self.drawings.items() if v.get("projectId") == pid]:
                            self.drawings.pop(did, None)

            self._ensure_default_project()

    def _find_project_dirs(self, root: str, pid: str) -> List[str]:
        found = []
        if not os.path.isdir(root):
            return found
        suffix = f"__{pid}"
        try:
            for entry in os.listdir(root):
                full = os.path.join(root, entry)
                if os.path.isdir(full) and entry.endswith(suffix):
                    found.append(full)
        except Exception:
            pass
        return found

    def _ensure_project_dir(self, root: str, proj: Dict[str, Any]) -> str:
        desired = os.path.join(root, self._project_folder_name(proj))
        existing = self._find_project_dirs(root, proj["id"])
        for old_dir in existing:
            if os.path.normcase(old_dir) != os.path.normcase(desired):
                try:
                    if not os.path.exists(desired):
                        os.rename(old_dir, desired)
                    else:
                        for fn in os.listdir(old_dir):
                            shutil.move(os.path.join(old_dir, fn), os.path.join(desired, fn))
                        shutil.rmtree(old_dir, ignore_errors=True)
                except Exception:
                    pass
        os.makedirs(desired, exist_ok=True)
        try:
            with open(os.path.join(desired, "project.meta.json"), "w", encoding="utf-8") as f:
                json.dump(proj, f, indent=2, ensure_ascii=False)
        except Exception:
            pass
        return desired

    def _persist_index(self):
        payload = {
            "version": 2,
            "activeProjectId": self.active_project_id,
            "projects": list(self.projects.values()),
            "deletedProjects": self.deleted_projects,
            "deletedDrawings": self.deleted_drawings,
            "updatedAt": now_ms(),
        }
        raw = json.dumps(payload, indent=2, ensure_ascii=False)
        for root in self._active_roots():
            try:
                os.makedirs(root, exist_ok=True)
                with open(os.path.join(root, "_workspace_index.json"), "w", encoding="utf-8") as f:
                    f.write(raw)
            except Exception:
                pass

    def _persist_drawing(self, drawing: Dict[str, Any]) -> Dict[str, str]:
        pid = drawing.get("projectId") or DEFAULT_PROJECT_ID
        proj = self.projects.get(pid)
        if not proj:
            ts = now_ms()
            proj = {
                "id": pid,
                "name": drawing.get("projectName") or DEFAULT_PROJECT_NAME,
                "locked": False,
                "createdAt": ts,
                "updatedAt": ts,
            }
            self.projects[pid] = proj
        drawing["projectName"] = proj["name"]
        drawing["projectLocked"] = bool(proj.get("locked", False))

        raw_json = json.dumps(drawing, indent=2, ensure_ascii=False)
        fname = self._drawing_file_name(drawing)
        suffix_id = f"__{drawing['id']}.sin.json"
        saved = {"local": "", "gdrive": ""}

        for idx, root in enumerate(self._active_roots()):
            try:
                pdir = self._ensure_project_dir(root, proj)
                target = os.path.join(pdir, fname)
                # Remove stale filename for same drawing ID inside same project folder if renamed
                for old_fn in os.listdir(pdir):
                    if old_fn.endswith(suffix_id) and old_fn != fname:
                        try:
                            os.remove(os.path.join(pdir, old_fn))
                        except Exception:
                            pass
                with open(target, "w", encoding="utf-8") as f:
                    f.write(raw_json)
                if idx == 0:
                    saved["local"] = target
                else:
                    saved["gdrive"] = target

                # Also export CSV summary if drawing contains PC measurements
                meas = drawing.get("measurements") or []
                if meas:
                    csv_path = target.replace(".sin.json", ".csv")
                    buf = io.StringIO()
                    w = csv.writer(buf)
                    w.writerow(["STT", "Gio", "GhiChu", "KhoangCach_mm", "KhoangCach_cm", "KhoangCach_m", "Nguon"])
                    for m in meas:
                        w.writerow([
                            m.get("seq", ""),
                            m.get("time", ""),
                            m.get("label", ""),
                            m.get("mm", ""),
                            m.get("cm", ""),
                            m.get("m", ""),
                            m.get("source", ""),
                        ])
                    with open(csv_path, "wb") as cf:
                        cf.write(b"\xef\xbb\xbf" + buf.getvalue().encode("utf-8"))
            except Exception:
                pass
        return saved

    def _delete_drawing_files(self, drawing_id: str, project_id: str):
        suffix_id = f"__{drawing_id}.sin.json"
        for root in self._active_roots():
            for pdir in self._find_project_dirs(root, project_id):
                try:
                    for fn in os.listdir(pdir):
                        if fn.endswith(suffix_id) or fn.endswith(f"__{drawing_id}.csv"):
                            try:
                                os.remove(os.path.join(pdir, fn))
                            except Exception:
                                pass
                except Exception:
                    pass

    def _delete_project_dirs(self, project_id: str):
        for root in self._active_roots():
            for pdir in self._find_project_dirs(root, project_id):
                shutil.rmtree(pdir, ignore_errors=True)

    # =========================================================================
    # PUBLIC CRUD API (LOCK-PROTECTED)
    # =========================================================================

    def get_workspace_payload(self, include_full_drawings: bool = False) -> Dict[str, Any]:
        with self._lock:
            self._ensure_default_project()
            projs = sorted(self.projects.values(), key=lambda x: int(x.get("updatedAt") or 0), reverse=True)
            draws = sorted(self.drawings.values(), key=lambda x: int(x.get("updatedAt") or 0), reverse=True)
            if not include_full_drawings:
                draws_out = []
                for d in draws:
                    draws_out.append({
                        "id": d["id"],
                        "projectId": d.get("projectId", DEFAULT_PROJECT_ID),
                        "projectName": d.get("projectName", DEFAULT_PROJECT_NAME),
                        "name": d.get("name", "Mặt bằng"),
                        "locked": bool(d.get("locked", False)),
                        "ceilingHeightMm": int(d.get("ceilingHeightMm") or 3000),
                        "wallCount": len(d.get("walls") or []),
                        "beamCount": len(d.get("beams") or []),
                        "measureCount": len(d.get("measurements") or []),
                        "source": d.get("source", "SIn"),
                        "updatedAt": int(d.get("updatedAt") or 0),
                    })
            else:
                draws_out = list(draws)

            active_proj = self.projects.get(self.active_project_id)
            local_dir = self._ensure_project_dir(self.local_root, active_proj) if active_proj else self.local_root
            gdrive_dir = ""
            if active_proj and self.gdrive_available():
                try:
                    gdrive_dir = os.path.join(self.gdrive_root, self._project_folder_name(active_proj))
                except Exception:
                    pass
            return {
                "ok": True,
                "activeProjectId": self.active_project_id,
                "activeProjectDir": local_dir,
                "activeGdriveDir": gdrive_dir,
                "gdriveMounted": self.gdrive_available(),
                "projects": projs,
                "drawings": draws_out,
                "deletedProjects": dict(self.deleted_projects),
                "deletedDrawings": dict(self.deleted_drawings),
            }

    def create_project(self, name: str) -> Dict[str, Any]:
        with self._lock:
            ts = now_ms()
            pid = uuid.uuid4().hex[:10]
            proj = {
                "id": pid,
                "name": (name or "").strip() or f"Dự án {len(self.projects) + 1}",
                "locked": False,
                "createdAt": ts,
                "updatedAt": ts,
            }
            self.projects[pid] = proj
            self.active_project_id = pid
            for root in self._active_roots():
                self._ensure_project_dir(root, proj)
            self._persist_index()
            return {"ok": True, "project": proj}

    def select_project(self, pid: str) -> Dict[str, Any]:
        with self._lock:
            if pid not in self.projects:
                return {"ok": False, "error": "Không tìm thấy dự án"}
            self.active_project_id = pid
            self._persist_index()
            return {"ok": True, "activeProjectId": pid, "project": self.projects[pid]}

    def update_project(self, pid: str, name: Optional[str] = None, locked: Optional[bool] = None) -> Dict[str, Any]:
        with self._lock:
            proj = self.projects.get(pid)
            if not proj:
                return {"ok": False, "error": "Không tìm thấy dự án"}
            if name is not None and name.strip():
                proj["name"] = name.strip()
            if locked is not None:
                proj["locked"] = bool(locked)
            proj["updatedAt"] = now_ms()
            for root in self._active_roots():
                self._ensure_project_dir(root, proj)
            # Propagate updated projectName to child drawings
            for d in self.drawings.values():
                if d.get("projectId") == pid:
                    d["projectName"] = proj["name"]
                    d["projectLocked"] = proj["locked"]
                    self._persist_drawing(d)
            self._persist_index()
            return {"ok": True, "project": proj}

    def delete_project(self, pid: str) -> Dict[str, Any]:
        with self._lock:
            proj = self.projects.get(pid)
            if not proj:
                return {"ok": False, "error": "Không tìm thấy dự án"}
            if proj.get("locked"):
                return {"ok": False, "error": f"Dự án '{proj['name']}' đang KHÓA chống xóa — hãy mở khóa trước!"}
            locked_children = [d["name"] for d in self.drawings.values() if d.get("projectId") == pid and d.get("locked")]
            if locked_children:
                return {
                    "ok": False,
                    "error": f"Không thể xóa dự án vì có {len(locked_children)} bản vẽ đang KHÓA ({locked_children[0]})!",
                }
            if len(self.projects) <= 1:
                return {"ok": False, "error": "Cần giữ lại ít nhất 1 dự án!"}

            ts = now_ms()
            self.projects.pop(pid, None)
            self.deleted_projects[pid] = ts
            for did in [k for k, v in self.drawings.items() if v.get("projectId") == pid]:
                self.drawings.pop(did, None)
                self.deleted_drawings[did] = ts
            self._delete_project_dirs(pid)
            self._ensure_default_project()
            self._persist_index()
            return {"ok": True, "deletedProjectId": pid, "activeProjectId": self.active_project_id}

    def save_drawing(self, drawing_data: Dict[str, Any]) -> Dict[str, Any]:
        with self._lock:
            d = dict(drawing_data)
            did = str(d.get("id") or "").strip() or uuid.uuid4().hex[:12]
            pid = str(d.get("projectId") or self.active_project_id or DEFAULT_PROJECT_ID).strip() or DEFAULT_PROJECT_ID
            ts = int(d.get("updatedAt") or now_ms())

            if pid not in self.projects:
                pname = str(d.get("projectName") or "").strip() or (
                    DEFAULT_PROJECT_NAME if pid == DEFAULT_PROJECT_ID else f"Dự án {pid[:6]}"
                )
                self.projects[pid] = {
                    "id": pid,
                    "name": pname,
                    "locked": bool(d.get("projectLocked", False)),
                    "createdAt": ts,
                    "updatedAt": ts,
                }
            proj = self.projects[pid]
            proj["updatedAt"] = max(int(proj.get("updatedAt") or 0), ts)

            existing = self.drawings.get(did)
            locked = bool(d.get("locked", existing.get("locked", False) if existing else False))
            d["id"] = did
            d["projectId"] = pid
            d["projectName"] = proj["name"]
            d["locked"] = locked
            d["updatedAt"] = ts
            d.setdefault("name", "Mặt bằng SIn")
            d.setdefault("ceilingHeightMm", 3000)
            d.setdefault("walls", [])
            d.setdefault("beams", [])
            d.setdefault("measurements", [])
            d.setdefault("driveFileId", existing.get("driveFileId", "") if existing else "")

            # If moved between projects, remove from old project folder
            if existing and existing.get("projectId") and existing.get("projectId") != pid:
                self._delete_drawing_files(did, existing["projectId"])

            self.drawings[did] = d
            self.deleted_drawings.pop(did, None)
            saved = self._persist_drawing(d)
            self._persist_index()
            return {"ok": True, "drawing": d, "saved": saved}

    def update_drawing(
        self,
        did: str,
        name: Optional[str] = None,
        locked: Optional[bool] = None,
        project_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        with self._lock:
            d = self.drawings.get(did)
            if not d:
                return {"ok": False, "error": "Không tìm thấy bản vẽ"}
            old_pid = d.get("projectId", DEFAULT_PROJECT_ID)
            if name is not None and name.strip():
                d["name"] = name.strip()
            if locked is not None:
                d["locked"] = bool(locked)
            if project_id and project_id in self.projects and project_id != old_pid:
                self._delete_drawing_files(did, old_pid)
                d["projectId"] = project_id
                d["projectName"] = self.projects[project_id]["name"]
            d["updatedAt"] = now_ms()
            saved = self._persist_drawing(d)
            self._persist_index()
            return {"ok": True, "drawing": d, "saved": saved}

    def delete_drawing(self, did: str) -> Dict[str, Any]:
        with self._lock:
            d = self.drawings.get(did)
            if not d:
                return {"ok": False, "error": "Không tìm thấy bản vẽ"}
            pid = d.get("projectId", DEFAULT_PROJECT_ID)
            proj = self.projects.get(pid)
            if d.get("locked"):
                return {"ok": False, "error": f"Bản vẽ '{d['name']}' đang KHÓA chống xóa — hãy mở khóa trước!"}
            if proj and proj.get("locked"):
                return {"ok": False, "error": f"Dự án '{proj['name']}' đang KHÓA — hãy mở khóa dự án trước khi xóa bản vẽ!"}
            self.drawings.pop(did, None)
            self.deleted_drawings[did] = now_ms()
            self._delete_drawing_files(did, pid)
            self._persist_index()
            return {"ok": True, "deletedDrawingId": did}

    def get_drawing(self, did: str) -> Optional[Dict[str, Any]]:
        with self._lock:
            return self.drawings.get(did)

    def get_skp_backup_targets(self, project_id: Optional[str], drawing_name: str) -> Dict[str, str]:
        with self._lock:
            pid = project_id if (project_id and project_id in self.projects) else self.active_project_id
            proj = self.projects.get(pid)
            if not proj:
                self._ensure_default_project()
                proj = self.projects[self.active_project_id]
            fname = safe_name(drawing_name or "BanVe_SketchUp", "BanVe_SketchUp") + ".skp"
            local_dir = self._ensure_project_dir(self.local_root, proj)
            out = {"projectId": proj["id"], "projectName": proj["name"], "local": os.path.join(local_dir, fname), "gdrive": ""}
            if self.gdrive_available():
                try:
                    gdir = self._ensure_project_dir(self.gdrive_root, proj)
                    out["gdrive"] = os.path.join(gdir, fname)
                except Exception:
                    pass
            return out

    # =========================================================================
    # TRUE BIDIRECTIONAL SYNC (ANDROID <-> PC <-> GOOGLE DRIVE)
    # =========================================================================

    def sync_merge(self, remote: Dict[str, Any]) -> Dict[str, Any]:
        """Merges Android workspace with PC + Google Drive workspace and returns the unified state."""
        with self._lock:
            r_projects = remote.get("projects") or []
            r_drawings = remote.get("drawings") or []
            r_del_p = remote.get("deletedProjects") or {}
            r_del_d = remote.get("deletedDrawings") or {}

            # 1) Merge tombstones
            for k, v in r_del_p.items():
                iv = int(v or 0)
                if iv > self.deleted_projects.get(k, 0):
                    self.deleted_projects[k] = iv
            for k, v in r_del_d.items():
                iv = int(v or 0)
                if iv > self.deleted_drawings.get(k, 0):
                    self.deleted_drawings[k] = iv

            # 2) Merge projects (LWW by updatedAt)
            for rp in r_projects:
                pid = str(rp.get("id") or "").strip()
                if not pid:
                    continue
                rts = int(rp.get("updatedAt") or now_ms())
                if self.deleted_projects.get(pid, 0) > rts and not rp.get("locked"):
                    continue
                cur = self.projects.get(pid)
                if cur is None or rts >= int(cur.get("updatedAt") or 0):
                    merged_p = {
                        "id": pid,
                        "name": str(rp.get("name") or DEFAULT_PROJECT_NAME),
                        "locked": bool(rp.get("locked", False)),
                        "createdAt": int(rp.get("createdAt") or (cur.get("createdAt") if cur else rts)),
                        "updatedAt": rts,
                    }
                    self.projects[pid] = merged_p
                    for root in self._active_roots():
                        self._ensure_project_dir(root, merged_p)

            # 3) Apply project deletions (NEVER delete locked project or project with locked children!)
            for pid, del_ts in list(self.deleted_projects.items()):
                cur = self.projects.get(pid)
                if not cur:
                    continue
                if cur.get("locked"):
                    # Lock wins over deletion!
                    self.deleted_projects.pop(pid, None)
                    continue
                if del_ts > int(cur.get("updatedAt") or 0):
                    has_locked_child = any(
                        d.get("projectId") == pid and d.get("locked") for d in self.drawings.values()
                    ) or any(
                        rd.get("projectId") == pid and rd.get("locked") for rd in r_drawings
                    )
                    if not has_locked_child:
                        self.projects.pop(pid, None)
                        self._delete_project_dirs(pid)
                        for did in [k for k, v in self.drawings.items() if v.get("projectId") == pid]:
                            self.drawings.pop(did, None)
                            self.deleted_drawings[did] = max(self.deleted_drawings.get(did, 0), del_ts)

            # 4) Merge drawings (LWW by updatedAt)
            for rd in r_drawings:
                did = str(rd.get("id") or "").strip()
                if not did:
                    continue
                rts = int(rd.get("updatedAt") or now_ms())
                if self.deleted_drawings.get(did, 0) > rts and not rd.get("locked"):
                    continue
                pid = str(rd.get("projectId") or DEFAULT_PROJECT_ID).strip() or DEFAULT_PROJECT_ID
                if pid not in self.projects:
                    if self.deleted_projects.get(pid, 0) > rts and not rd.get("locked"):
                        continue
                    self.projects[pid] = {
                        "id": pid,
                        "name": str(rd.get("projectName") or DEFAULT_PROJECT_NAME),
                        "locked": bool(rd.get("projectLocked", False)),
                        "createdAt": rts,
                        "updatedAt": rts,
                    }
                cur = self.drawings.get(did)
                if cur is None or rts >= int(cur.get("updatedAt") or 0):
                    merged_d = dict(rd)
                    merged_d["id"] = did
                    merged_d["projectId"] = pid
                    merged_d["projectName"] = self.projects[pid]["name"]
                    merged_d["locked"] = bool(rd.get("locked", False))
                    merged_d["updatedAt"] = rts
                    # Preserve PC measurement log if remote didn't carry it
                    if cur and not merged_d.get("measurements") and cur.get("measurements"):
                        merged_d["measurements"] = cur["measurements"]
                    if cur and cur.get("projectId") != pid:
                        self._delete_drawing_files(did, cur["projectId"])
                    self.drawings[did] = merged_d
                    self._persist_drawing(merged_d)

            # 5) Apply drawing deletions (NEVER delete locked drawing or child of locked project!)
            for did, del_ts in list(self.deleted_drawings.items()):
                cur = self.drawings.get(did)
                if not cur:
                    continue
                pid = cur.get("projectId", DEFAULT_PROJECT_ID)
                parent_locked = bool(self.projects.get(pid, {}).get("locked", False))
                if cur.get("locked") or parent_locked:
                    self.deleted_drawings.pop(did, None)
                    continue
                if del_ts > int(cur.get("updatedAt") or 0):
                    self.drawings.pop(did, None)
                    self._delete_drawing_files(did, pid)

            self._ensure_default_project()
            self._persist_index()
            return self.get_workspace_payload(include_full_drawings=True)
