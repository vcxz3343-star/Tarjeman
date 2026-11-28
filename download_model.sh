#!/usr/bin/env bash
# Downloads the offline English speech model and places it inside the app.
# Run once from the project folder before building:  bash download_model.sh
set -e
MODEL=vosk-model-small-en-us-0.15
DEST=app/src/main/assets/model-en-us

cd "$(dirname "$0")"
curl -L -o /tmp/$MODEL.zip https://alphacephei.com/vosk/models/$MODEL.zip
rm -rf "$DEST" /tmp/$MODEL
unzip -q /tmp/$MODEL.zip -d /tmp
mkdir -p app/src/main/assets
mv /tmp/$MODEL "$DEST"
echo "Done: model placed in $DEST"
