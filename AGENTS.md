# Notes for agents and contributors

LabConstrictor-Fiji is the Fiji plugin that runs the tools of installed LabConstrictor apps. How it works, and how to build and test it: [technical reference](docs/REFERENCE.md#build-and-test).

## Documentation

Each topic of the LabConstrictor ecosystem has exactly one owner page; every other page links to it. The table of owners is "Sources of truth" in the [`AGENTS.md` of LabConstrictor-Site](https://github.com/CellMigrationLab/LabConstrictor-Site/blob/main/AGENTS.md#sources-of-truth).

- This repository owns the **Fiji guide**: [`docs/user-guide.md`](docs/user-guide.md), published on the website as the [Fiji guide](https://cellmigrationlab.github.io/LabConstrictor-Site/guides/fiji/). It is the only page with the install steps, the menu path, the troubleshooting list and the current version number. Update the version there when a release is made.
- Every other page (`README.md`, `docs/REFERENCE.md`, `docs/UI_AUDIT.md`, release notes) links to the guide instead of repeating its steps or the version.
- The website downloads `docs/user-guide.md` at build time, so its links and pictures must be absolute (`https://...`).
- Writing rules (sentence case, link text that says where it goes, no "click here", plain words) are in the Site's [`DESIGN.md`](https://github.com/CellMigrationLab/LabConstrictor-Site/blob/main/DESIGN.md).

## Before you say it is done

- `mvn -B package` and `tests/lint_groovy.sh`.
- `python tests/run_cases.py <case> ...` for the cases your change touches. All of them take about an hour; GitHub runs them on the pull request.
- Do not loosen a check or a test to make it pass. Say what you ran, and what you could not.

## Independent review

Before a change to code, checks, Actions, schemas, licences or what becomes public is merged, an agent
that did not write it reviews it. Start one without this conversation, or ask the owner to. Give it the
number of the pull request, and say what is unfinished on purpose. A corrected typo or an ordinary new
record does not need this.

If you are the reviewer:

- Follow this section as it is on `main`. Change nothing on GitHub; work in your own new copy.
- Read the change before you run it. If it comes from a stranger, run it only where there are no
  passwords or private files. Use invented data, and keep private details out of the report.
- Check that each claim in the description is true, and that the pull request points at `main`.
- Run the checks and builds on `main` and on the change, without steps that publish or write issues.
  Compare the results: the description must explain every difference.
- Try to break it: files that passed before, things people really do, mistakes, and tests that cannot fail.
- Look for private information that becomes public, permissions that are too wide, owners or licences
  that nothing confirms, and other places that need the same change.
- Report first in two plain sentences: is it safe, and what must the owner decide? Then the verdict
  (merge, merge after corrections, or do not merge) and the commit, and the problems, the most serious
  first: where, how you showed it, what happens because of it, and the smallest correction. Say what you
  only suspect and what you could not check. No remarks about style.

If you wrote the change, check each finding before you correct it; a reviewer can be wrong. Tell the owner
which ones you did not follow and why. Do not merge unless the owner asked you to.
