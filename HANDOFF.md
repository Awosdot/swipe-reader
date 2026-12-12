# Handoff

State: this repo now holds two apps, reader/ (Glide Reader) and shelf/ (Glide Shelf). One workflow builds both and publishes releases glide-reader and glide-shelf. Glide Flow lives in the flow-reader repo.
Done: auto scroll, side slider, jump to end (all apps); reading time stats and mark series read (shelf).
Older releases (latest, shelf) are the previous apps and are no longer rebuilt.
Next: install the three Glide APKs on the tablet, test, report anything odd.

## Super Glider (super/)
New app, id com.awoo.superglider, release tag super-glider. Based on Glide Flow plus hand made groups
(virtual, stored in prefs gm:/gname:/gmo:/go:), Tidy suggestions (object Tidy in PdfStore.kt), loose books filter.
Workflow matrix now has slug per app. Signing key cache: signing-key-super-glider-v1 (GitHub deletes unused caches after 7 days).
