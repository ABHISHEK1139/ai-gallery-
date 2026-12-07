"""Phone-owned identity snapshots resolved against immutable PC observations."""
from collections import defaultdict
import math
import re


def validate_snapshot(table, value):
    for flag in ("deleted", "confirmed", "manual_lock", "is_ignored", "is_hidden"):
        if flag in value and type(value[flag]) is not bool:
            raise ValueError(f"{flag} must be a boolean")
    if table == "phone_people":
        for field in ("display_name", "name", "merged_into_uuid"):
            if field in value and value[field] is not None and (not isinstance(value[field], str) or len(value[field]) > (128 if field == "merged_into_uuid" else 200)):
                raise ValueError(f"Invalid {field}")
    if table != "decisions" or value.get("deleted"):
        return
    if value.get("action", "link") not in ("link", "assign", "reassign", "reject"):
        raise ValueError("Invalid identity decision action")
    person = value.get("person_uuid")
    if not isinstance(person, str) or not person or len(person) > 128:
        raise ValueError("Identity decision requires person_uuid")
    if value.get("observation_id"):
        if not isinstance(value["observation_id"], str) or len(value["observation_id"]) > 128:
            raise ValueError("Invalid observation_id")
        return
    if not re.fullmatch(r"[0-9a-f]{64}", str(value.get("file_hash", ""))):
        raise ValueError("Identity decision requires observation_id or file_hash and face location")
    box = value.get("bbox_norm")
    if not isinstance(box, list) or len(box) != 4 or any(type(v) not in (int, float) or not math.isfinite(v) or not 0 <= v <= 1 for v in box) or not box[0] < box[2] or not box[1] < box[3]:
        raise ValueError("Invalid identity face bbox_norm")
    timestamp = value.get("timestamp_sec", value.get("segment_time_sec"))
    if timestamp is not None and (type(timestamp) not in (int, float) or not math.isfinite(timestamp) or timestamp < 0):
        raise ValueError("Invalid identity face timestamp")


class IdentityLinks:
    def __init__(self, people, decisions, observations, matches, version=0):
        self.people = {person["person_uuid"]: person for person in people}
        self.version = version
        self.groups, by_hash = defaultdict(list), defaultdict(list)
        by_id = {}
        for obs in observations:
            self.groups[obs["pc_person_id"]].append(obs)
            by_hash[obs["file_hash"]].append(obs)
            by_id[obs["observation_id"]] = obs
        self.links, self.rejected, self.revisions = defaultdict(set), defaultdict(set), defaultdict(int)
        self.explicit = set()
        for decision in decisions:
            if decision.get("deleted") or not decision.get("confirmed", decision.get("manual_lock", False)):
                continue
            candidates = ([by_id[decision["observation_id"]]] if decision.get("observation_id") in by_id
                else by_hash.get(decision.get("file_hash"), []))
            candidates = [obs for obs in candidates if matches(decision, obs)]
            if len(candidates) != 1 or not decision.get("person_uuid"):
                continue
            key = candidates[0]["observation_id"]
            person = self.canonical_person(decision["person_uuid"])
            self.revisions[key] = max(self.revisions[key], int(decision.get("edit_revision", decision.get("revision", 0))))
            if decision.get("action", "link") == "reject":
                self.rejected[key].add(person or decision["person_uuid"])
            else:
                self.explicit.add(key)
                if person:
                    self.links[key].add(person)
        self.group_links = {}
        for pc_id, rows in self.groups.items():
            identities = set()
            conflicted = False
            for obs in rows:
                key = obs["observation_id"]
                direct = self.links[key] - self.rejected[key]
                identities.update(direct)
                conflicted |= key in self.explicit and len(direct) != 1
            self.group_links[pc_id] = next(iter(identities)) if len(identities) == 1 and not conflicted else None

    def canonical_person(self, person):
        visited = set()
        while person in self.people and person not in visited:
            visited.add(person)
            record = self.people[person]
            if record.get("deleted"):
                return None
            if record.get("merged_into_uuid"):
                person = record["merged_into_uuid"]
            else:
                return person
        return None

    def annotate(self, observation):
        obs = dict(observation)
        key = obs["observation_id"]
        direct = self.links[key] - self.rejected[key]
        person, basis = None, "unresolved"
        if key in self.explicit:
            if len(direct) == 1:
                person, basis = next(iter(direct)), "phone_confirmed"
        else:
            proposed = self.group_links.get(obs["pc_person_id"])
            if proposed and proposed not in self.rejected[key]:
                person, basis = proposed, "pc_group_inferred"
        record = self.people.get(person, {})
        obs.update(person_uuid=person, display_name=record.get("display_name", record.get("name")),
            identity_status="linked" if person else "needs_review", identity_basis=basis,
            identity_version=self.version, person_edit_revision=record.get("edit_revision", 0),
            decision_revision=self.revisions[key])
        return obs

    def summaries(self, hashes=None):
        output = []
        for pc_id, rows in self.groups.items():
            if hashes is not None and not any(obs["file_hash"] in hashes for obs in rows):
                continue
            linked = self.group_links[pc_id]
            record = self.people.get(linked, {})
            output.append({"pc_person_id": pc_id, "person_uuid": linked,
                "display_name": record.get("display_name", record.get("name")),
                "edit_revision": record.get("edit_revision", 0),
                "link_revision": max((self.revisions[obs["observation_id"]] for obs in rows), default=0),
                "identity_version": self.version, "identity_scope": "cluster_summary",
                "status": "linked" if linked else "needs_review",
                "is_hidden": bool(record.get("is_ignored", record.get("is_hidden", False))),
                "rejected_person_uuids": sorted(set().union(*(self.rejected[obs["observation_id"]] for obs in rows))),
                "observation_count": len(rows),
                "observations": [self.annotate(obs) for obs in sorted(rows, key=lambda obs: obs.get("quality", 0), reverse=True)[:3]]})
        return output
