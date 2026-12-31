-- Ordinary WMA is sent as-is unless this speaker explicitly opts in.
ALTER TABLE devices ADD COLUMN wma_mp3 INTEGER NOT NULL DEFAULT 0 CHECK (wma_mp3 IN (0, 1));
