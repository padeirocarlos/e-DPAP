-- GPS becomes optional on a registered actor. Bulk-imported / legacy interviews
-- often have no coordinates and cannot be re-collected; such an actor is still
-- registered (publish no longer blocks on missing GPS) but carries no map point.
-- The generated `geom` already yields NULL when either coordinate is NULL
-- (ST_MakePoint(NULL, NULL) -> NULL), and the range CHECKs are satisfied by NULL,
-- so only the NOT NULL constraints need to be dropped.
ALTER TABLE actor ALTER COLUMN latitude  DROP NOT NULL;
ALTER TABLE actor ALTER COLUMN longitude DROP NOT NULL;
