SELECT m.pos, v.mediaKey, v.name, v.path, v.size, v.dateModified
FROM imported AS m JOIN identity AS v ON v.i = m.i AND v.mediaKey = m.mediaKey
WHERE m.pos > ?
  AND (CAST(? AS INTEGER) = 0 OR (
      SELECT count(*) FROM label AS l
      WHERE l.i = m.i AND l.id IN (/*fixed*/NULL)
        AND NOT EXISTS (SELECT 1 FROM excluded AS e WHERE e.i = l.i AND e.id = l.id)
  ) = CAST(? AS INTEGER))
  AND (CAST(? AS INTEGER) = 0 OR (
      SELECT count(DISTINCT d.acceptedKey) FROM decision AS d
      WHERE d.i = m.i AND d.acceptedKey IN (/*open*/NULL)
  ) = CAST(? AS INTEGER))
  AND (? = '' OR CASE WHEN EXISTS (SELECT 1 FROM person_override WHERE i = m.i)
      THEN EXISTS (SELECT 1 FROM override_group WHERE i = m.i AND scope = ? AND localId = ?)
      ELSE EXISTS (SELECT 1 FROM reported_group WHERE i = m.i AND scope = ? AND localId = ?)
  END)
ORDER BY m.pos LIMIT ?
