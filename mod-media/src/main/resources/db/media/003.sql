-- zaehlt die Versuche des Transcode-Jobs (crash_loop: eine Datei, die das Programm immer wieder abstuerzen laesst)
ALTER TABLE files ADD COLUMN attempts int NOT NULL DEFAULT 0;
