SELECT EXISTS (
    SELECT 1 FROM imported WHERE typeof(pos) <> 'integer'
    UNION ALL SELECT 1 FROM label WHERE typeof(pos) <> 'integer'
    UNION ALL SELECT 1 FROM reported_group WHERE typeof(pos) <> 'integer'
    UNION ALL SELECT 1 FROM tag WHERE typeof(pos) <> 'integer'
    UNION ALL SELECT 1 FROM person_override WHERE typeof(pos) <> 'integer'
    UNION ALL SELECT 1 FROM override_group WHERE typeof(pos) <> 'integer'
    UNION ALL SELECT 1 FROM excluded WHERE typeof(pos) <> 'integer' OR typeof(mapPos) <> 'integer'
    UNION ALL SELECT 1 FROM decision WHERE typeof(pos) <> 'integer' OR typeof(mapPos) <> 'integer'
    -- Each map has its own positions. Gaps after deletion are valid.
    UNION ALL SELECT 1 FROM excluded GROUP BY i HAVING min(mapPos) <> max(mapPos)
    UNION ALL SELECT 1 FROM excluded GROUP BY mapPos HAVING min(i) <> max(i)
    UNION ALL SELECT 1 FROM decision GROUP BY i HAVING min(mapPos) <> max(mapPos)
    UNION ALL SELECT 1 FROM decision GROUP BY mapPos HAVING min(i) <> max(i)
)
