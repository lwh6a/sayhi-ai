package dev.sayhi.notes;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** 一个可独立阅读的笔记列表查询示例。 */
public final class NoteService {
    public record Note(long id, String title, String body, boolean favorite, boolean archived, Instant updatedAt) {}

    public List<Note> search(List<Note> notes, String keyword) {
        String query = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        return notes.stream()
                .filter(note -> !note.archived())
                .filter(note -> note.title().toLowerCase(Locale.ROOT).contains(query)
                        || note.body().toLowerCase(Locale.ROOT).contains(query))
                .sorted(Comparator.comparing(Note::updatedAt).reversed().thenComparingLong(Note::id))
                .toList();
    }
}
