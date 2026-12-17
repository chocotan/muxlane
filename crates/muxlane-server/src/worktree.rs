//! Git worktree discovery, creation, and reuse for interactive sessions.
use muxlane_core::protocol::{WorktreeInfo, WorktreeListResult};
use std::path::{Component, Path, PathBuf};
use tokio::process::Command;

pub const MANAGED_WORKTREES_DIR: &str = ".muxlane-worktrees";
const GIT_EXCLUDE_ENTRY: &str = "/.muxlane-worktrees/";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedWorktree {
    pub workdir: PathBuf,
    pub label: String,
    pub is_main: bool,
}

#[derive(Debug)]
pub enum WorktreeError {
    InvalidSpec(String),
    NotGitRepo(PathBuf),
    UnbornHead(PathBuf),
    PathNotFound(String),
    NotDirectory(String),
    OccupiedPath(PathBuf),
    GitFailed(String),
}

impl std::fmt::Display for WorktreeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidSpec(reason) => write!(f, "invalid worktree: {reason}"),
            Self::NotGitRepo(path) => {
                write!(
                    f,
                    "project is not a git repository (cannot create worktree): {}",
                    path.display()
                )
            }
            Self::UnbornHead(path) => {
                write!(
                    f,
                    "git repository has no commits yet (HEAD does not exist): {}",
                    path.display()
                )
            }
            Self::PathNotFound(path) => {
                write!(f, "worktree directory does not exist: {path}")
            }
            Self::NotDirectory(path) => {
                write!(f, "worktree path is not a directory: {path}")
            }
            Self::OccupiedPath(path) => {
                write!(
                    f,
                    "worktree target path already exists and is not a git worktree: {}",
                    path.display()
                )
            }
            Self::GitFailed(message) => write!(f, "git worktree failed: {message}"),
        }
    }
}

impl std::error::Error for WorktreeError {}

#[derive(Debug, Clone)]
struct RawWorktree {
    path: PathBuf,
    head: Option<String>,
    branch: Option<String>,
    bare: bool,
}

pub async fn list_worktrees(project_path: &Path) -> WorktreeListResult {
    let Ok(current_toplevel) = git_toplevel(project_path).await else {
        return WorktreeListResult::default();
    };
    let raw = match git_list_worktrees_raw(&current_toplevel).await {
        Ok(list) => list,
        Err(_) => {
            return WorktreeListResult {
                is_git_repo: true,
                worktrees: Vec::new(),
            };
        }
    };
    let non_bare: Vec<RawWorktree> = raw
        .into_iter()
        .filter(|item| !item.bare && item.path.is_dir())
        .collect();
    let main_root = non_bare
        .first()
        .map(|item| canonical_or_self(&item.path))
        .unwrap_or_else(|| canonical_or_self(&current_toplevel));
    let managed_prefix = main_root.join(MANAGED_WORKTREES_DIR);

    let worktrees = non_bare
        .into_iter()
        .enumerate()
        .map(|(index, item)| {
            let canonical = canonical_or_self(&item.path);
            let is_main = index == 0 || canonical == main_root;
            let managed = !is_main && canonical.starts_with(&managed_prefix);
            let name = item.branch.clone().unwrap_or_else(|| {
                canonical
                    .file_name()
                    .map(|v| v.to_string_lossy().into_owned())
                    .unwrap_or_else(|| canonical.display().to_string())
            });
            let head = item.head.map(|sha| sha.chars().take(7).collect());
            WorktreeInfo {
                path: canonical,
                branch: item.branch,
                name,
                head,
                is_main,
                managed,
            }
        })
        .collect();

    WorktreeListResult {
        is_git_repo: true,
        worktrees,
    }
}

/// Resolves an optional user worktree specification into an actual working directory.
///
/// Behavior:
/// - Empty / whitespace -> `Ok(None)` (caller uses `project_path`).
/// - Explicit path (`/…`, `~/…`, `./…`, `../…`) -> reuses that existing directory (detecting its
///   git branch label if possible).
/// - Worktree/branch name (e.g. `feat/login`) -> reuses an existing worktree checked out on that
///   branch or already living at `<repo>/.muxlane-worktrees/<name>`, or creates one via
///   `git worktree add` (using an existing local/remote branch if present, or creating a new
///   branch from the project's current `HEAD`). Also adds `/.muxlane-worktrees/` to git's
///   `info/exclude`.
pub async fn resolve_or_prepare_worktree(
    project_path: &Path,
    raw_spec: &str,
) -> Result<Option<ResolvedWorktree>, WorktreeError> {
    let spec = raw_spec.trim();
    if spec.is_empty() {
        return Ok(None);
    }
    if spec.chars().any(char::is_control) {
        return Err(WorktreeError::InvalidSpec(
            "worktree must not contain control characters".into(),
        ));
    }

    if looks_like_path(spec) {
        return resolve_existing_path_worktree(project_path, spec)
            .await
            .map(Some);
    }

    let current_toplevel = git_toplevel(project_path)
        .await
        .map_err(|_| WorktreeError::NotGitRepo(project_path.to_path_buf()))?;
    validate_branch_name(&current_toplevel, spec).await?;

    // Best-effort prune so previously removed directories do not block reuse/creation.
    let _ = git_output(&current_toplevel, &["worktree", "prune"]).await;

    let canonical_project = canonical_or_self(project_path);
    let canonical_current_top = canonical_or_self(&current_toplevel);
    let subpath = canonical_project
        .strip_prefix(&canonical_current_top)
        .ok()
        .filter(|p| !p.as_os_str().is_empty())
        .map(Path::to_path_buf);

    let listed = list_worktrees(&current_toplevel).await;
    let main_root = listed
        .worktrees
        .iter()
        .find(|wt| wt.is_main)
        .map(|wt| wt.path.clone())
        .unwrap_or_else(|| canonical_current_top.clone());

    // 1. Reuse if any existing worktree is already checked out on this exact branch.
    if let Some(existing) = listed
        .worktrees
        .iter()
        .find(|wt| wt.branch.as_deref() == Some(spec))
    {
        return Ok(Some(ResolvedWorktree {
            workdir: apply_subpath(&existing.path, subpath.as_deref()),
            label: spec.to_string(),
            is_main: existing.is_main,
        }));
    }

    // 2. Compute managed path under `<main_root>/.muxlane-worktrees/<spec>`.
    let managed_target = build_managed_path(&main_root, spec)?;
    if managed_target.exists() {
        let canonical_target = canonical_or_self(&managed_target);
        if let Some(existing) = listed
            .worktrees
            .iter()
            .find(|wt| wt.path == canonical_target)
        {
            return Ok(Some(ResolvedWorktree {
                workdir: apply_subpath(&existing.path, subpath.as_deref()),
                label: existing
                    .branch
                    .clone()
                    .unwrap_or_else(|| spec.to_string()),
                is_main: existing.is_main,
            }));
        }
        return Err(WorktreeError::OccupiedPath(managed_target));
    }

    // 3. Ensure repository has a valid HEAD commit before creating a new worktree.
    let base_commit = git_rev_parse_head(project_path)
        .await
        .ok_or_else(|| WorktreeError::UnbornHead(project_path.to_path_buf()))?;

    ensure_git_exclude(&current_toplevel).await;

    if let Some(parent) = managed_target.parent() {
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|err| WorktreeError::GitFailed(err.to_string()))?;
    }

    let local_ref = format!("refs/heads/{spec}");
    let remote_ref = format!("refs/remotes/origin/{spec}");
    let target_str = managed_target.to_string_lossy().into_owned();

    let output = if git_ref_exists(&main_root, &local_ref).await {
        Command::new("git")
            .arg("-C")
            .arg(&main_root)
            .args(["worktree", "add", &target_str, spec])
            .output()
            .await
    } else if git_ref_exists(&main_root, &remote_ref).await {
        let remote_spec = format!("origin/{spec}");
        Command::new("git")
            .arg("-C")
            .arg(&main_root)
            .args(["worktree", "add", "--track", "-b", spec, &target_str, &remote_spec])
            .output()
            .await
    } else {
        Command::new("git")
            .arg("-C")
            .arg(&main_root)
            .args(["worktree", "add", "-b", spec, &target_str, &base_commit])
            .output()
            .await
    }
    .map_err(|err| WorktreeError::GitFailed(err.to_string()))?;

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
        let detail = if !stderr.is_empty() { stderr } else { stdout };
        return Err(WorktreeError::GitFailed(detail));
    }

    let canonical_created = canonical_or_self(&managed_target);
    Ok(Some(ResolvedWorktree {
        workdir: apply_subpath(&canonical_created, subpath.as_deref()),
        label: spec.to_string(),
        is_main: false,
    }))
}

fn looks_like_path(spec: &str) -> bool {
    spec == "~"
        || spec.starts_with("~/")
        || spec.starts_with('/')
        || spec == "."
        || spec == ".."
        || spec.starts_with("./")
        || spec.starts_with("../")
}

async fn resolve_existing_path_worktree(
    project_path: &Path,
    spec: &str,
) -> Result<ResolvedWorktree, WorktreeError> {
    let expanded = expand_path(project_path, spec)?;
    let meta = tokio::fs::metadata(&expanded).await.map_err(|err| {
        if err.kind() == std::io::ErrorKind::NotFound {
            WorktreeError::PathNotFound(spec.to_string())
        } else {
            WorktreeError::InvalidSpec(err.to_string())
        }
    })?;
    if !meta.is_dir() {
        return Err(WorktreeError::NotDirectory(spec.to_string()));
    }
    let canonical_target = canonical_or_self(&expanded);
    let canonical_project = canonical_or_self(project_path);

    let listed = list_worktrees(project_path).await;
    if let Some(matched) = listed
        .worktrees
        .iter()
        .find(|wt| wt.path == canonical_target)
    {
        let is_main = matched.is_main || canonical_target == canonical_project;
        return Ok(ResolvedWorktree {
            workdir: canonical_target,
            label: matched.name.clone(),
            is_main,
        });
    }

    let branch = git_current_branch(&canonical_target).await;
    let fallback_name = canonical_target
        .file_name()
        .map(|v| v.to_string_lossy().into_owned())
        .unwrap_or_else(|| canonical_target.display().to_string());
    Ok(ResolvedWorktree {
        workdir: canonical_target.clone(),
        label: branch.unwrap_or(fallback_name),
        is_main: canonical_target == canonical_project,
    })
}

fn expand_path(project_path: &Path, spec: &str) -> Result<PathBuf, WorktreeError> {
    if spec == "~" {
        return std::env::var_os("HOME")
            .map(PathBuf::from)
            .ok_or_else(|| WorktreeError::InvalidSpec("HOME is not set".into()));
    }
    if let Some(rest) = spec.strip_prefix("~/") {
        return std::env::var_os("HOME")
            .map(PathBuf::from)
            .map(|home| home.join(rest))
            .ok_or_else(|| WorktreeError::InvalidSpec("HOME is not set".into()));
    }
    if spec.starts_with('~') {
        return Err(WorktreeError::InvalidSpec(
            "~user paths are not supported; use ~ or ~/...".into(),
        ));
    }
    let path = PathBuf::from(spec);
    if path.is_absolute() {
        Ok(path)
    } else {
        Ok(project_path.join(path))
    }
}

async fn validate_branch_name(repo_dir: &Path, name: &str) -> Result<(), WorktreeError> {
    if name.starts_with('-')
        || name.starts_with('/')
        || name.ends_with('/')
        || name.contains('\\')
        || name.chars().any(char::is_whitespace)
    {
        return Err(WorktreeError::InvalidSpec(format!(
            "invalid worktree / branch name: {name}"
        )));
    }
    for comp in Path::new(name).components() {
        if !matches!(comp, Component::Normal(_)) {
            return Err(WorktreeError::InvalidSpec(format!(
                "invalid worktree / branch name: {name}"
            )));
        }
    }
    let ok = Command::new("git")
        .arg("-C")
        .arg(repo_dir)
        .args(["check-ref-format", "--branch", name])
        .output()
        .await
        .is_ok_and(|out| out.status.success());
    if !ok {
        return Err(WorktreeError::InvalidSpec(format!(
            "invalid git branch name: {name}"
        )));
    }
    Ok(())
}

fn build_managed_path(main_root: &Path, spec: &str) -> Result<PathBuf, WorktreeError> {
    let mut target = main_root.join(MANAGED_WORKTREES_DIR);
    let mut has_component = false;
    for comp in Path::new(spec).components() {
        match comp {
            Component::Normal(part) => {
                target.push(part);
                has_component = true;
            }
            _ => {
                return Err(WorktreeError::InvalidSpec(format!(
                    "unsafe worktree name: {spec}"
                )));
            }
        }
    }
    if !has_component {
        return Err(WorktreeError::InvalidSpec("empty worktree name".into()));
    }
    Ok(target)
}

fn apply_subpath(worktree_root: &Path, subpath: Option<&Path>) -> PathBuf {
    if let Some(rel) = subpath {
        let candidate = worktree_root.join(rel);
        if candidate.is_dir() {
            return candidate;
        }
    }
    worktree_root.to_path_buf()
}

fn canonical_or_self(path: &Path) -> PathBuf {
    std::fs::canonicalize(path).unwrap_or_else(|_| path.to_path_buf())
}

async fn ensure_git_exclude(repo_dir: &Path) {
    let Ok(common_dir_raw) = git_output(repo_dir, &["rev-parse", "--git-common-dir"]).await else {
        return;
    };
    let common_dir = PathBuf::from(common_dir_raw.trim());
    let common_dir = if common_dir.is_absolute() {
        common_dir
    } else {
        repo_dir.join(common_dir)
    };
    let exclude_path = common_dir.join("info").join("exclude");
    if let Some(parent) = exclude_path.parent() {
        let _ = tokio::fs::create_dir_all(parent).await;
    }
    let existing = tokio::fs::read_to_string(&exclude_path)
        .await
        .unwrap_or_default();
    let already_present = existing.lines().any(|line| {
        matches!(
            line.trim(),
            "/.muxlane-worktrees/" | ".muxlane-worktrees/" | ".muxlane-worktrees"
        )
    });
    if already_present {
        return;
    }
    let mut next = existing;
    if !next.is_empty() && !next.ends_with('\n') {
        next.push('\n');
    }
    next.push_str(GIT_EXCLUDE_ENTRY);
    next.push('\n');
    let _ = tokio::fs::write(&exclude_path, next).await;
}

async fn git_toplevel(dir: &Path) -> anyhow::Result<PathBuf> {
    let out = git_output(dir, &["rev-parse", "--show-toplevel"]).await?;
    Ok(PathBuf::from(out.trim()))
}

async fn git_rev_parse_head(dir: &Path) -> Option<String> {
    git_output(dir, &["rev-parse", "--verify", "HEAD"])
        .await
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

async fn git_current_branch(dir: &Path) -> Option<String> {
    git_output(dir, &["symbolic-ref", "--short", "HEAD"])
        .await
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

async fn git_ref_exists(repo_dir: &Path, full_ref: &str) -> bool {
    Command::new("git")
        .arg("-C")
        .arg(repo_dir)
        .args(["show-ref", "--verify", "--quiet", full_ref])
        .output()
        .await
        .is_ok_and(|o| o.status.success())
}

async fn git_output(dir: &Path, args: &[&str]) -> anyhow::Result<String> {
    let out = Command::new("git")
        .arg("-C")
        .arg(dir)
        .args(args)
        .output()
        .await?;
    if !out.status.success() {
        let stderr = String::from_utf8_lossy(&out.stderr).trim().to_string();
        anyhow::bail!("{stderr}");
    }
    Ok(String::from_utf8_lossy(&out.stdout).into_owned())
}

async fn git_list_worktrees_raw(repo_dir: &Path) -> anyhow::Result<Vec<RawWorktree>> {
    let out = git_output(repo_dir, &["worktree", "list", "--porcelain"]).await?;
    Ok(parse_worktree_porcelain(&out))
}

fn parse_worktree_porcelain(raw: &str) -> Vec<RawWorktree> {
    let mut results = Vec::new();
    let mut current: Option<RawWorktree> = None;

    for line in raw.lines() {
        let line = line.trim_end_matches('\r');
        if line.is_empty() {
            if let Some(item) = current.take() {
                results.push(item);
            }
            continue;
        }
        if let Some(path) = line.strip_prefix("worktree ") {
            if let Some(item) = current.take() {
                results.push(item);
            }
            current = Some(RawWorktree {
                path: PathBuf::from(path),
                head: None,
                branch: None,
                bare: false,
            });
        } else if let Some(item) = current.as_mut() {
            if let Some(head) = line.strip_prefix("HEAD ") {
                item.head = Some(head.trim().to_string());
            } else if let Some(branch_ref) = line.strip_prefix("branch ") {
                let short = branch_ref
                    .trim()
                    .strip_prefix("refs/heads/")
                    .unwrap_or(branch_ref.trim());
                item.branch = Some(short.to_string());
            } else if line == "bare" {
                item.bare = true;
            }
        }
    }
    if let Some(item) = current {
        results.push(item);
    }
    results
}

#[cfg(test)]
mod tests {
    use super::*;

    fn init_git_repo(dir: &Path) {
        let run = |args: &[&str]| {
            let status = std::process::Command::new("git")
                .args(args)
                .current_dir(dir)
                .status()
                .expect("run git");
            assert!(status.success(), "git {:?} failed", args);
        };
        run(&["init", "-b", "main"]);
        run(&["config", "user.email", "test@muxlane.dev"]);
        run(&["config", "user.name", "Muxlane Test"]);
        std::fs::write(dir.join("README.md"), "hello\n").unwrap();
        std::fs::create_dir_all(dir.join("packages/web")).unwrap();
        std::fs::write(dir.join("packages/web/index.ts"), "export {};\n").unwrap();
        run(&["add", "."]);
        run(&["-c", "commit.gpgsign=false", "commit", "-m", "initial"]);
    }

    #[tokio::test]
    async fn creates_reuses_and_lists_managed_worktrees_and_excludes_dir() {
        let tmp = tempfile::tempdir().unwrap();
        let repo = tmp.path();
        init_git_repo(repo);

        // Empty spec -> None
        assert!(resolve_or_prepare_worktree(repo, "   ")
            .await
            .unwrap()
            .is_none());

        // Create nested branch worktree
        let first = resolve_or_prepare_worktree(repo, "feat/login")
            .await
            .unwrap()
            .expect("resolved worktree");
        assert!(!first.is_main);
        assert_eq!(first.label, "feat/login");
        assert!(first.workdir.join("README.md").exists());
        assert!(first
            .workdir
            .ends_with(Path::new(".muxlane-worktrees/feat/login")));

        // Verify .git/info/exclude ignores .muxlane-worktrees/ so git status stays clean
        let status = std::process::Command::new("git")
            .args(["status", "--porcelain"])
            .current_dir(repo)
            .output()
            .unwrap();
        assert!(
            String::from_utf8_lossy(&status.stdout).trim().is_empty(),
            "expected clean git status, got: {}",
            String::from_utf8_lossy(&status.stdout)
        );

        // Reusing the same branch name returns the exact same worktree without error
        let second = resolve_or_prepare_worktree(repo, "feat/login")
            .await
            .unwrap()
            .expect("reused worktree");
        assert_eq!(second.workdir, first.workdir);
        assert_eq!(second.label, "feat/login");
        assert!(!second.is_main);

        // Reusing by explicit path also works
        let by_path = resolve_or_prepare_worktree(repo, &first.workdir.display().to_string())
            .await
            .unwrap()
            .expect("reused by path");
        assert_eq!(by_path.workdir, first.workdir);
        assert_eq!(by_path.label, "feat/login");
        assert!(!by_path.is_main);

        // Reusing main branch resolves to main worktree
        let main_wt = resolve_or_prepare_worktree(repo, "main")
            .await
            .unwrap()
            .expect("main worktree");
        assert!(main_wt.is_main);
        assert_eq!(main_wt.workdir, std::fs::canonicalize(repo).unwrap());

        // Listing returns both main and managed worktrees
        let listed = list_worktrees(repo).await;
        assert!(listed.is_git_repo);
        assert_eq!(listed.worktrees.len(), 2);
        assert!(listed.worktrees[0].is_main);
        assert_eq!(listed.worktrees[0].branch.as_deref(), Some("main"));
        assert!(!listed.worktrees[1].is_main);
        assert!(listed.worktrees[1].managed);
        assert_eq!(listed.worktrees[1].branch.as_deref(), Some("feat/login"));
    }

    #[tokio::test]
    async fn reuses_existing_local_branch_not_yet_checked_out() {
        let tmp = tempfile::tempdir().unwrap();
        let repo = tmp.path();
        init_git_repo(repo);

        assert!(std::process::Command::new("git")
            .args(["branch", "existing-branch"])
            .current_dir(repo)
            .status()
            .unwrap()
            .success());

        let resolved = resolve_or_prepare_worktree(repo, "existing-branch")
            .await
            .unwrap()
            .unwrap();
        assert_eq!(resolved.label, "existing-branch");
        assert!(!resolved.is_main);
        assert!(resolved.workdir.is_dir());
        assert_eq!(
            git_current_branch(&resolved.workdir).await.as_deref(),
            Some("existing-branch")
        );
    }

    #[tokio::test]
    async fn preserves_monorepo_subdirectory_in_created_worktree() {
        let tmp = tempfile::tempdir().unwrap();
        let repo = tmp.path();
        init_git_repo(repo);
        let subproject = repo.join("packages/web");

        let resolved = resolve_or_prepare_worktree(&subproject, "fix/ui")
            .await
            .unwrap()
            .unwrap();
        assert!(!resolved.is_main);
        assert_eq!(resolved.label, "fix/ui");
        assert!(resolved
            .workdir
            .ends_with(Path::new(".muxlane-worktrees/fix/ui/packages/web")));
        assert!(resolved.workdir.join("index.ts").exists());
    }

    #[tokio::test]
    async fn rejects_invalid_names_and_non_git_dirs() {
        let non_git = tempfile::tempdir().unwrap();
        let err = resolve_or_prepare_worktree(non_git.path(), "feat/a")
            .await
            .unwrap_err();
        assert!(matches!(err, WorktreeError::NotGitRepo(_)));
        assert!(!list_worktrees(non_git.path()).await.is_git_repo);

        let git_tmp = tempfile::tempdir().unwrap();
        init_git_repo(git_tmp.path());
        for bad in ["-evil", "a..b", "bad space", "foo\nbar"] {
            let err = resolve_or_prepare_worktree(git_tmp.path(), bad)
                .await
                .unwrap_err();
            assert!(
                matches!(err, WorktreeError::InvalidSpec(_)),
                "expected InvalidSpec for {bad:?}, got {err:?}"
            );
        }
    }
}
