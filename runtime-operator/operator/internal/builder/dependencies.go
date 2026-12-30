package builder

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"

	"gopkg.in/yaml.v3"
)

// Weaver emits one root importer. Pass data separately so dependency names and
// specifiers are never interpolated into shell commands or Dockerfile content.
func writeDependencies(workspace, content string) error {
	var lock struct {
		Importers map[string]struct {
			Dependencies map[string]struct {
				Specifier string
			}
		}
	}
	if err := yaml.Unmarshal([]byte(content), &lock); err != nil {
		return errors.New("invalid dependency lock")
	}
	root, ok := lock.Importers["."]
	if !ok || len(lock.Importers) != 1 {
		return errors.New("expected a single root importer")
	}
	deps := make(map[string]string, len(root.Dependencies))
	for name, dep := range root.Dependencies {
		if name == "" || dep.Specifier == "" {
			return errors.New("invalid dependency specifier")
		}
		deps[name] = dep.Specifier
	}
	body, err := json.Marshal(deps)
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(workspace, "weaver-dependencies.json"), body, 0o644)
}

// Update the install stage only. A missing or repointed platform package would
// invalidate the runtime itself, even if pnpm could install the new importer.
const projectManifest = `const fs=require("node:fs"),p=require("./package.json"),d=require("./weaver-dependencies.json");for(const [name,spec] of Object.entries(p.dependencies||{})){if(!Object.hasOwn(d,name)||d[name]!==spec)throw Error("platform dependency mismatch")}p.dependencies=d;p.packageManager??="pnpm@9.15.4";fs.writeFileSync("package.json",JSON.stringify(p))`
