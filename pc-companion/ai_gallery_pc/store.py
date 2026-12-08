"""PC-owned derived data. No originals or crops are stored in this database."""
import contextlib
import hashlib
import json
import math
import sqlite3
import threading
import time
import uuid
from pathlib import Path

try:
    import numpy as _np
except Exception:
    _np = None


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def fingerprint(value):
    return hashlib.sha256(canonical(value).encode()).hexdigest()


def unit(vector):
    values = [float(v) for v in vector]
    norm = math.sqrt(sum(v * v for v in values))
    if not values or not math.isfinite(norm) or norm < 1e-8:
        raise ValueError("Invalid face signature")
    return [v / norm for v in values]


def similarity(a, b):
    return sum(x * y for x, y in zip(a, b)) if len(a) == len(b) else -1.0


def iou(a, b):
    intersection = max(0, min(a[2], b[2]) - max(a[0], b[0])) * max(0, min(a[3], b[3]) - max(a[1], b[1]))
    area = lambda r: max(0, r[2] - r[0]) * max(0, r[3] - r[1])
    return intersection / max(1e-9, area(a) + area(b) - intersection)


class PcStore:
    def __init__(self, path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._face_cache_lock = threading.Lock()
        self._face_ref_cache = {}
        with self.connection() as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS media(
                    library TEXT, hash TEXT, authorized INTEGER NOT NULL, generation INTEGER NOT NULL,
                    metadata TEXT NOT NULL, PRIMARY KEY(library,hash));
                CREATE TABLE IF NOT EXISTS tasks(
                    library TEXT, hash TEXT, stage TEXT, signature TEXT, status TEXT NOT NULL,
                    provenance TEXT NOT NULL, result TEXT, error TEXT, attempts INTEGER NOT NULL,
                    updated REAL NOT NULL, PRIMARY KEY(library,hash,stage,signature));
                CREATE INDEX IF NOT EXISTS task_status ON tasks(library,status,stage);
                CREATE TABLE IF NOT EXISTS people(
                    library TEXT, pc_id TEXT, model TEXT NOT NULL, PRIMARY KEY(library,pc_id));
                CREATE TABLE IF NOT EXISTS observations(
                    library TEXT, id TEXT, hash TEXT NOT NULL, pc_id TEXT NOT NULL,
                    model TEXT NOT NULL, data TEXT NOT NULL, vector TEXT NOT NULL,
                    PRIMARY KEY(library,id));
                CREATE INDEX IF NOT EXISTS observation_person ON observations(library,pc_id,hash);
                CREATE INDEX IF NOT EXISTS observation_media ON observations(library,hash);
                CREATE TABLE IF NOT EXISTS phone_people(
                    library TEXT, uuid TEXT, revision INTEGER NOT NULL, data TEXT NOT NULL,
                    PRIMARY KEY(library,uuid));
                CREATE TABLE IF NOT EXISTS decisions(
                    library TEXT, id TEXT, revision INTEGER NOT NULL, data TEXT NOT NULL,
                    PRIMARY KEY(library,id));
                CREATE TABLE IF NOT EXISTS edit_history(
                    library TEXT, id TEXT, revision INTEGER, data TEXT NOT NULL,
                    PRIMARY KEY(library,id,revision));
                CREATE TABLE IF NOT EXISTS notes(
                    library TEXT, hash TEXT, revision INTEGER NOT NULL, data TEXT NOT NULL,
                    PRIMARY KEY(library,hash));
                CREATE TABLE IF NOT EXISTS receipts(
                    library TEXT, batch TEXT, digest TEXT NOT NULL, acknowledged REAL NOT NULL,
                    cleaned INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(library,batch));
                CREATE TABLE IF NOT EXISTS identity_versions(
                    library TEXT PRIMARY KEY, version INTEGER NOT NULL);
                CREATE VIRTUAL TABLE IF NOT EXISTS media_fts USING fts5(library UNINDEXED, hash UNINDEXED, text);
            """)

    @contextlib.contextmanager
    def connection(self):
        db = sqlite3.connect(self.path, timeout=30)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA synchronous=NORMAL")
        db.execute("PRAGMA temp_store=MEMORY")
        db.execute("PRAGMA cache_size=-32768")
        try:
            with db:
                yield db
        finally:
            db.close()

    def _invalidate_face_cache(self, library=None):
        with self._face_cache_lock:
            if library is None:
                self._face_ref_cache.clear()
            else:
                for key in [k for k in self._face_ref_cache if k[0] == library]:
                    self._face_ref_cache.pop(key, None)

    def authorize(self, library, file_hash, metadata):
        with self.connection() as db:
            db.execute("""INSERT INTO media VALUES(?,?,1,1,?) ON CONFLICT(library,hash)
                DO UPDATE SET authorized=1, metadata=excluded.metadata""", (library, file_hash, canonical(metadata)))
            return db.execute("SELECT generation FROM media WHERE library=? AND hash=?", (library, file_hash)).fetchone()[0]

    def generation(self, library, file_hash):
        with self.connection() as db:
            row = db.execute("SELECT generation FROM media WHERE library=? AND hash=? AND authorized=1", (library, file_hash)).fetchone()
            return row[0] if row else None

    def revoke(self, library, hashes):
        with self.connection() as db:
            self._bump_identity(db, library)
            for file_hash in hashes:
                db.execute("""INSERT INTO media VALUES(?,?,0,1,'{}') ON CONFLICT(library,hash)
                    DO UPDATE SET authorized=0,generation=generation+1""", (library, file_hash))
                for table in ("tasks", "observations", "media_fts"):
                    db.execute(f"DELETE FROM {table} WHERE library=? AND hash=?", (library, file_hash))
        self._invalidate_face_cache(library)

    def source_segments(self, library, source_hashes):
        with self.connection() as db:
            rows = db.execute("SELECT hash,metadata FROM media WHERE library=?", (library,)).fetchall()
        matches = set()
        for row in rows:
            part = json.loads(row["metadata"]).get("video_segment")
            if isinstance(part, dict) and part.get("source_file_hash") in source_hashes:
                matches.add(row["hash"])
        return matches

    def forget_library(self, library):
        with self.connection() as db:
            for table in ("media", "tasks", "people", "observations", "phone_people", "decisions", "notes", "edit_history", "receipts", "media_fts", "identity_versions"):
                db.execute(f"DELETE FROM {table} WHERE library=?", (library,))
        self._invalidate_face_cache(library)

    def cached(self, library, file_hash, stage, provenance):
        with self.connection() as db:
            row = db.execute("""SELECT result FROM tasks WHERE library=? AND hash=? AND stage=?
                AND signature=? AND status='done' AND EXISTS(
                    SELECT 1 FROM media WHERE library=? AND hash=? AND authorized=1)""",
                (library, file_hash, stage, fingerprint(provenance), library, file_hash)).fetchone()
            return json.loads(row[0]) if row else None

    def begin(self, library, file_hash, stage, provenance):
        with self.connection() as db:
            db.execute("""INSERT INTO tasks VALUES(?,?,?,?,'running',?,NULL,NULL,1,?)
                ON CONFLICT(library,hash,stage,signature) DO UPDATE SET status='running',
                attempts=attempts+1,error=NULL,updated=excluded.updated""",
                (library, file_hash, stage, fingerprint(provenance), canonical(provenance), time.time()))

    def finish(self, library, file_hash, stage, provenance, generation, result=None, error=None):
        with self.connection() as db:
            current = db.execute("SELECT generation FROM media WHERE library=? AND hash=? AND authorized=1", (library, file_hash)).fetchone()
            if not current or current[0] != generation:
                return False
            db.execute("""UPDATE tasks SET status=?,result=?,error=?,updated=?
                WHERE library=? AND hash=? AND stage=? AND signature=?""",
                ("failed" if error else "done", canonical(result) if result is not None else None,
                 str(error)[:2000] if error else None, time.time(), library, file_hash, stage, fingerprint(provenance)))
            return True

    def summary(self, library=None):
        with self.connection() as db:
            where, args = (" WHERE library=?", (library,)) if library else ("", ())
            return [dict(r) for r in db.execute("SELECT status,stage,count(*) AS count FROM tasks" + where + " GROUP BY status,stage", args)]

    def recover_interrupted_tasks(self):
        with self.connection() as db:
            cur = db.execute(
                "UPDATE tasks SET status='failed', error=COALESCE(error, 'Interrupted by PC restart'), updated=? WHERE status='running'",
                (time.time(),),
            )
            return cur.rowcount

    def completed_keys(self, library):
        with self.connection() as db:
            return {(r[0], r[1], r[2]) for r in db.execute("""SELECT t.hash,t.stage,t.signature FROM tasks t
                JOIN media m ON m.library=t.library AND m.hash=t.hash
                WHERE t.library=? AND t.status='done' AND m.authorized=1""", (library,))}

    def record_receipt(self, library, batch, digest, cleaned=False):
        with self.connection() as db:
            old = db.execute("SELECT digest FROM receipts WHERE library=? AND batch=?", (library, batch)).fetchone()
            if old and old[0] != digest:
                raise ValueError("Receipt digest changed")
            db.execute("""INSERT INTO receipts VALUES(?,?,?,?,?) ON CONFLICT(library,batch)
                DO UPDATE SET cleaned=max(cleaned,excluded.cleaned)""", (library, batch, digest, time.time(), int(cleaned)))

    def apply_edits(self, library, people=(), decisions=(), notes=()):
        """Full entity snapshots with monotonically increasing revisions, including undo snapshots."""
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            changed = False
            accepted = {"people": [], "decisions": [], "notes": []}
            for table, key, values in (("phone_people", "person_uuid", people), ("decisions", "decision_id", decisions), ("notes", "file_hash", notes)):
                for value in values:
                    if not isinstance(value, dict):
                        raise ValueError("People edits must be objects")
                    entity_id = value.get(key) or (value.get("correction_uuid") if table == "decisions" else None)
                    if not isinstance(entity_id, str) or not entity_id or len(entity_id) > 128:
                        raise ValueError(f"Missing {key}")
                    value = dict(value)
                    if table == "decisions" and "bbox_norm_json" in value:
                        value["bbox_norm"] = json.loads(value["bbox_norm_json"])
                        value["confirmed"] = value.get("action") in ("assign", "reassign") and value.get("status") == "active"
                    revision = value.get("edit_revision", value.get("note_revision", value.get("revision", value.get("updated_at", 0))))
                    if isinstance(revision, bool) or not isinstance(revision, int) or revision < 0:
                        raise ValueError("Edit revision must be a nonnegative integer")
                    id_column = "uuid" if table == "phone_people" else ("hash" if table == "notes" else "id")
                    old = db.execute(f"SELECT revision,data FROM {table} WHERE library=? AND {id_column}=?", (library, entity_id)).fetchone()
                    data = canonical(value)
                    if old and revision <= old[0]:
                        if revision == old[0] and data != old[1]:
                            raise ValueError("Conflicting edit at the same revision")
                        accepted[{"phone_people": "people", "decisions": "decisions", "notes": "notes"}[table]].append(
                            {key: entity_id, "stored_revision": old[0], "status": "unchanged" if revision == old[0] else "stale_ignored"})
                        continue
                    if table != "notes":
                        from ai_gallery_pc.identity import validate_snapshot
                        validate_snapshot(table, value)
                    db.execute(f"INSERT OR REPLACE INTO {table} VALUES(?,?,?,?)", (library, entity_id, revision, data))
                    db.execute("INSERT OR IGNORE INTO edit_history VALUES(?,?,?,?)", (library, f"{table}:{entity_id}", revision, data))
                    changed = changed or table != "notes"
                    accepted[{"phone_people": "people", "decisions": "decisions", "notes": "notes"}[table]].append(
                        {key: entity_id, "stored_revision": revision, "status": "applied"})
            if people:
                snapshots = {r[0]: json.loads(r[1]) for r in db.execute("SELECT uuid,data FROM phone_people WHERE library=?", (library,))}
                for start in snapshots:
                    seen, current = set(), start
                    while current in snapshots and snapshots[current].get("merged_into_uuid"):
                        if current in seen:
                            raise ValueError("Person merge cycle is not allowed")
                        seen.add(current)
                        current = snapshots[current]["merged_into_uuid"]
            if changed:
                self._bump_identity(db, library)
            accepted["identity_version"] = self._identity_version(db, library)
            return accepted

    @staticmethod
    def _bump_identity(db, library):
        db.execute("""INSERT INTO identity_versions VALUES(?,1) ON CONFLICT(library)
            DO UPDATE SET version=version+1""", (library,))

    @staticmethod
    def _identity_version(db, library):
        row = db.execute("SELECT version FROM identity_versions WHERE library=?", (library,)).fetchone()
        return row[0] if row else 0

    def _identity_context(self, db, library):
        from ai_gallery_pc.identity import IdentityLinks
        people = [json.loads(r[0]) for r in db.execute("SELECT data FROM phone_people WHERE library=?", (library,))]
        decisions = [json.loads(r[0]) for r in db.execute("SELECT data FROM decisions WHERE library=?", (library,))]
        observations = [json.loads(r[0]) for r in db.execute("""SELECT o.data FROM observations o JOIN media m
            ON m.library=o.library AND m.hash=o.hash WHERE o.library=? AND m.authorized=1 ORDER BY o.id""", (library,))]
        return IdentityLinks(people, decisions, observations, self._decision_matches, self._identity_version(db, library)), observations

    def identity_version(self, library):
        with self.connection() as db:
            return self._identity_version(db, library)

    def identity_state(self, library, entity="people", after_id="", limit=200, expected_version=None):
        sources = {"people": ("phone_people", "uuid"), "decisions": ("decisions", "id"),
            "observations": ("observations", "id")}
        if entity not in sources or not 1 <= limit <= 500:
            raise ValueError("Invalid identity inventory page")
        table, key = sources[entity]
        with self.connection() as db:
            db.execute("BEGIN")
            version = self._identity_version(db, library)
            if expected_version is not None and version != expected_version:
                raise ValueError("Identity inventory changed; restart pagination")
            if entity == "observations":
                links, observations = self._identity_context(db, library)
                rows = [obs for obs in observations if obs["observation_id"] > after_id][:limit + 1]
                entries = [links.annotate(obs) for obs in rows[:limit]]
                ids = [obs["observation_id"] for obs in rows]
            else:
                rows = db.execute(f"SELECT {key},data FROM {table} WHERE library=? AND {key}>? ORDER BY {key} LIMIT ?",
                    (library, after_id, limit + 1)).fetchall()
                entries = [json.loads(row[1]) for row in rows[:limit]]
                ids = [row[0] for row in rows]
        return {"library_id": library, "entity": entity, "identity_version": version, "items": entries,
            "next_after_id": ids[limit - 1] if len(ids) > limit else None}

    def annotate_faces(self, library, observations):
        with self.connection() as db:
            db.execute("BEGIN")
            links, _ = self._identity_context(db, library)
            return [links.annotate(obs) for obs in observations]

    def ingest_faces(self, library, file_hash, model, observations, generation):
        """Use only authorized signatures from the same model. Never merge existing identities."""
        with self.connection() as db:
            row = db.execute("SELECT generation FROM media WHERE library=? AND hash=? AND authorized=1", (library, file_hash)).fetchone()
            if not row or row[0] != generation:
                return []
            cache_key = (library, model)
            with self._face_cache_lock:
                cached_refs = self._face_ref_cache.get(cache_key)
            if cached_refs is None:
                references = db.execute("""SELECT o.id, o.hash, o.pc_id, o.vector FROM observations o JOIN media m
                    ON o.library=m.library AND o.hash=m.hash WHERE o.library=? AND o.model=? AND m.authorized=1""", (library, model)).fetchall()
                refs = [(r["pc_id"], json.loads(r["vector"]), r["id"], r["hash"]) for r in references]
            else:
                refs = list(cached_refs)
            # Pre-pack NumPy matrix when available for fast exact cosine similarity on large galleries
            use_numpy = _np is not None and len(refs) >= 16 and len({len(r[1]) for r in refs}) == 1
            ref_matrix = _np.asarray([r[1] for r in refs], dtype=_np.float64) if use_numpy else None
            ref_pcs = [r[0] for r in refs]
            extra_refs = []
            output = []
            occupied = {}
            for observation in observations:
                obs = dict(observation)
                vector = unit(obs.pop("signature"))
                box = obs["bbox_norm"]
                if len(box) != 4 or not all(math.isfinite(v) and 0 <= v <= 1 for v in box) or box[0] >= box[2] or box[1] >= box[3]:
                    raise ValueError("Invalid normalized face box")
                obs_id = fingerprint([file_hash, model, box, obs.get("timestamp_sec"), obs.get("orientation", 0)])
                existing = db.execute("SELECT pc_id FROM observations WHERE library=? AND id=?", (library, obs_id)).fetchone()
                if existing:
                    pc_id = existing[0]
                else:
                    scores = {}
                    if use_numpy and ref_matrix is not None and ref_matrix.shape[1] == len(vector):
                        q = _np.asarray(vector, dtype=_np.float64)
                        dots = (ref_matrix @ q).tolist()
                        for pc, score in zip(ref_pcs, dots):
                            scores.setdefault(pc, []).append(score)
                        for pc, ref_vec in extra_refs:
                            scores.setdefault(pc, []).append(similarity(vector, ref_vec))
                    else:
                        for pc, ref_vec, _, _ in refs:
                            scores.setdefault(pc, []).append(similarity(vector, ref_vec))
                    # Two views, where available, must support a match; one lucky outlier cannot merge relatives.
                    is_illustrated = bool(obs.pop("illustrated_scene", False))
                    raw_norm = obs.get("raw_norm")
                    quality = float(obs.get("quality", 1.0) or 0.0)
                    min_cluster_sim = 0.55 if is_illustrated else 0.62
                    ranked = sorted(((sum(sorted(v, reverse=True)[:2]) / min(2, len(v)), pc) for pc, v in scores.items()), reverse=True)
                    certain = ranked and ranked[0][0] >= min_cluster_sim and (len(ranked) == 1 or ranked[0][0] - ranked[1][0] >= 0.08)
                    if certain and ranked[0][1] in occupied.get(obs.get("timestamp_sec"), set()):
                        certain = False
                    if not certain:
                        if is_illustrated:
                            continue
                        if raw_norm is not None and (float(raw_norm) < 16.0 or (quality < 0.75 and float(raw_norm) < 18.0)):
                            continue
                    pc_id = ranked[0][1] if certain else "pcperson_" + uuid.uuid4().hex
                    db.execute("INSERT OR IGNORE INTO people VALUES(?,?,?)", (library, pc_id, model))
                obs.update(observation_id=obs_id, pc_person_id=pc_id, file_hash=file_hash, face_model_revision=model)
                db.execute("INSERT OR REPLACE INTO observations VALUES(?,?,?,?,?,?,?)", (library, obs_id, file_hash, pc_id, model, canonical(obs), canonical(vector)))
                refs.append((pc_id, vector, obs_id, file_hash))
                extra_refs.append((pc_id, vector))
                occupied.setdefault(obs.get("timestamp_sec"), set()).add(pc_id)
                output.append(obs)
            # Replace observations only for this model. Keep previous model results usable until a successful rebuild.
            keep = {o["observation_id"] for o in output}
            filtered_refs = []
            for pc_id, vec, rid, rhash in refs:
                if rhash == file_hash and rid not in keep:
                    db.execute("DELETE FROM observations WHERE library=? AND id=?", (library, rid))
                else:
                    filtered_refs.append((pc_id, vec, rid, rhash))
            self._bump_identity(db, library)
        with self._face_cache_lock:
            self._face_ref_cache[cache_key] = filtered_refs
        return self.annotate_faces(library, output)

    def people_updates(self, library, hashes=None):
        with self.connection() as db:
            db.execute("BEGIN")
            links, _ = self._identity_context(db, library)
            return links.summaries(hashes)

    @staticmethod
    def _decision_matches(decision, obs):
        # Even an explicit PC ID link must retain an authorized supporting observation.
        if decision.get("pc_person_id") and decision["pc_person_id"] != obs["pc_person_id"]:
            return False
        if decision.get("observation_id"):
            return decision["observation_id"] == obs["observation_id"]
        if decision.get("file_hash") != obs["file_hash"]:
            return False
        box = decision.get("bbox_norm")
        if not isinstance(box, list) or len(box) != 4:
            return False
        t1, t2 = decision.get("timestamp_sec", decision.get("segment_time_sec")), obs.get("timestamp_sec")
        return (t1 is None) == (t2 is None) and (t1 is None or abs(t1 - t2) <= 0.25) and decision.get("orientation", 0) == obs.get("orientation", 0) and iou(box, obs["bbox_norm"]) >= 0.7

    def index_text(self, library, file_hash, result, generation):
        text = []
        for payload in (result.get("stage_results") or {}).values():
            if not isinstance(payload, dict):
                continue
            for key in ("captions", "ocr", "utterances"):
                text.extend(
                    str(v.get("text", v.get("transcript", "")))
                    for v in (payload.get(key) or [])
                    if isinstance(v, dict)
                )
        with self.connection() as db:
            current = db.execute("SELECT generation FROM media WHERE library=? AND hash=? AND authorized=1", (library, file_hash)).fetchone()
            if not current or current[0] != generation:
                return
            db.execute("DELETE FROM media_fts WHERE library=? AND hash=?", (library, file_hash))
            db.execute("INSERT INTO media_fts VALUES(?,?,?)", (library, file_hash, " ".join(text)))

    def recent_tasks(self, library, limit=100):
        with self.connection() as db:
            return [{**dict(r), "provenance": json.loads(r["provenance"])} for r in db.execute("""SELECT hash,stage,status,provenance,error,attempts,updated
                FROM tasks WHERE library=? ORDER BY updated DESC LIMIT ?""", (library, limit))]

    def search(self, library, query, limit=50):
        terms = ' AND '.join('"' + term.replace('"', '""') + '"' for term in query.split())
        if not terms:
            return []
        with self.connection() as db:
            return [dict(r) for r in db.execute("""SELECT media_fts.hash,snippet(media_fts,2,'[',']','…',30) AS evidence
                FROM media_fts JOIN media m ON m.library=media_fts.library AND m.hash=media_fts.hash
                WHERE media_fts MATCH ? AND media_fts.library=? AND m.authorized=1 ORDER BY bm25(media_fts) LIMIT ?""", (terms, library, limit))]
