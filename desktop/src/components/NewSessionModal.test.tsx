import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { NewSessionModal } from "./NewSessionModal";

describe("NewSessionModal worktree UI", () => {
  const projects = [
    {
      id: "proj_1",
      name: "muxlane",
      path: "/home/dev/muxlane",
      branch: "main",
      agents: [],
    },
  ];
  const presetsByProject = {
    proj_1: [
      {
        id: "pi",
        label: "Pi",
        agent_type: "pi" as const,
        program: "pi",
        args: [],
        env: {},
        require_installed: true,
      },
      {
        id: "shell",
        label: "Shell",
        agent_type: "shell" as const,
        program: "/bin/zsh",
        args: [],
        env: {},
        require_installed: false,
      },
    ],
  };

  it("renders Git Worktree input and existing worktree chips with square corners", () => {
    const html = renderToStaticMarkup(
      <NewSessionModal
        open
        projects={projects}
        initialProjectId="proj_1"
        defaultSurface="chat"
        presetsByProject={presetsByProject}
        worktreesByProject={{
          proj_1: {
            is_git_repo: true,
            worktrees: [
              {
                path: "/home/dev/muxlane",
                branch: "main",
                name: "main",
                head: "abcdef1",
                is_main: true,
                managed: false,
              },
              {
                path: "/home/dev/muxlane/.muxlane-worktrees/feat/login",
                branch: "feat/login",
                name: "feat/login",
                head: "1234567",
                is_main: false,
                managed: true,
              },
            ],
          },
        }}
        onLoadPresets={async () => presetsByProject.proj_1}
        onLoadWorktrees={async () => ({ is_git_repo: true, worktrees: [] })}
        onClose={() => {}}
        onSpawn={async () => null}
        onCreateWebSession={() => null}
      />,
    );

    expect(html).toContain("Git Worktree（可选）");
    expect(html).toContain("主目录 (main)");
    expect(html).toContain("feat/login");
    expect(html).not.toContain("rounded");
  });
});
