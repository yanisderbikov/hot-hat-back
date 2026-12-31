-- Keep a team result even for training games excluded from the rating history.
ALTER TABLE hh_highlight_player
    ADD COLUMN final_place integer,
    ADD COLUMN final_score integer,
    ADD COLUMN final_team_name text;

-- Only recover scores from rooms still showing the exact finished game.
WITH standings AS (
    SELECT g.id,t.team_id,t.name,t.score,
           rank() OVER (PARTITION BY g.id ORDER BY t.score DESC)::int AS place
      FROM hh_highlight_game g
      JOIN room r ON r.id=g.room_id AND r.game_number=g.game_number
      JOIN room_team t ON t.room_id=r.id
     WHERE r.phase='finished' AND r.technical_termination IS NULL
       AND EXISTS (SELECT FROM hh_highlight_player x WHERE x.game_id=g.id AND x.team_id=t.team_id)
)
UPDATE hh_highlight_player p
   SET final_place=s.place,final_score=s.score,final_team_name=s.name
  FROM standings s
 WHERE p.game_id=s.id AND p.team_id=s.team_id;
