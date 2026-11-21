import sys, glob, yaml

class StrictLoader(yaml.SafeLoader):
    pass

def no_dup_keys(loader, node, deep=False):
    mapping = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in mapping:
            raise yaml.constructor.ConstructorError(
                "while constructing a mapping", node.start_mark,
                "found duplicate key %r" % (key,), key_node.start_mark)
        mapping[key] = loader.construct_object(value_node, deep=deep)
    return mapping

StrictLoader.add_constructor(yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, no_dup_keys)

ok = True
for path in sorted(glob.glob(".github/workflows/*.yml")) + sorted(glob.glob("*.yml")):
    try:
        with open(path, encoding="utf-8") as fh:
            doc = yaml.load(fh, Loader=StrictLoader)
    except Exception as exc:
        ok = False
        print("FAIL %-45s %s" % (path, str(exc).splitlines()[0]))
        continue
    if path.startswith(".github/workflows/"):
        trig = doc.get("on", doc.get(True))
        jobs = doc.get("jobs") or {}
        steps = sum(len(j.get("steps", [])) for j in jobs.values())
        print("OK   %-45s triggers=%-38s jobs=%s steps=%d"
              % (path, list(trig.keys()) if isinstance(trig, dict) else trig,
                 list(jobs.keys()), steps))
    else:
        print("OK   %-45s (compose/config)" % path)
sys.exit(0 if ok else 1)
