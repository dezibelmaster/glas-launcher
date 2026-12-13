# Hinweise für Claude

## GitHub Actions: Speicher sparen

Der kostenlose Actions-Speicher des Kontos ist auf 0,5 GB begrenzt. Von jeder App soll nur die neueste Version (APK/exe) als Artifact gespeichert bleiben.

Jeder Workflow, der eine APK mit `actions/upload-artifact` hochlädt, braucht deshalb:

1. Auf Job-Ebene:
   ```yaml
   permissions:
     contents: read
     actions: write
   ```
2. Direkt nach dem Upload diesen Schritt, mit `ARTIFACT_NAME` = Name des Artifacts:
   ```yaml
   - name: Alte APKs löschen
     uses: actions/github-script@v7
     env:
       ARTIFACT_NAME: MeineApp
     with:
       script: |
         const name = process.env.ARTIFACT_NAME;
         const arts = await github.paginate(github.rest.actions.listArtifactsForRepo, {
           owner: context.repo.owner, repo: context.repo.repo, name, per_page: 100,
         });
         for (const a of arts) {
           if (a.workflow_run?.id === context.runId) continue;
           await github.rest.actions.deleteArtifact({
             owner: context.repo.owner, repo: context.repo.repo, artifact_id: a.id,
           });
           core.info(`Gelöscht: ${a.name} #${a.id} (${a.created_at})`);
         }
   ```

Vorlage: `.github/workflows/build.yml` im Repo `dezibelmaster/allgemein`.

## Releases: automatisch

Releases nicht mehr von Hand anlegen und den Nutzer nicht bitten, APKs hochzuladen. Der Workflow
`.github/workflows/release.yml` baut bei jedem Push auf `main` und veröffentlicht selbst:

- `v<versionName aus app/build.gradle.kts>` mit `GlasLauncher-<Version>.apk`, Text aus `changelog.json` (de)
- `browser-v<versionName aus browser/build.gradle.kts>` mit den beiden `GlasBrowser-…apk`

Ein Release entsteht nur, wenn es die Version noch nicht gibt. Für ein Update also: `versionName`/`versionCode`
erhöhen, `changelog.json` ergänzen, auf `main` pushen. Danach prüfen, ob der Lauf grün ist.
