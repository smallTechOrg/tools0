package com.tools0.source.trello;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.tools0.source.Source;
import com.tools0.source.SourceRepository;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * A tenant's Trello source: the boards chosen for indexing. Trello itself comes from Zer0 (SMA-219, see
 * {@link TrelloAccess}), so the source row exists without any stored credential. A key and token stored by an older
 * tools0 are deleted by migration V13. Reads and writes only the database;
 * never calls Trello.
 */
@Service
public class TrelloConnection {

    public static final String KIND = "TRELLO";
    public static final String NAME = "Trello";
    public static final String VISIBILITY = "SHARED";
    static final String BOARDS = "boards";

    private static final Gson GSON = new Gson();

    private final SourceRepository sources;

    public TrelloConnection(SourceRepository sources) {
        this.sources = sources;
    }

    public Optional<Source> source(long tenantId) {
        return sources.find(tenantId, KIND, NAME);
    }

    /** The boards chosen for indexing. */
    public List<TrelloBoard> boards(long tenantId) {
        return source(tenantId)
                .map(s -> GSON.<List<TrelloBoard>>fromJson(sources.configList(tenantId, s.id(), BOARDS),
                        new TypeToken<List<TrelloBoard>>() {}.getType()))
                .orElse(List.of());
    }

    /** Replaces the board selection, creating the source row if needed. */
    public void setBoards(long tenantId, List<TrelloBoard> boards) {
        Source source = sources.findOrCreate(tenantId, KIND, NAME, VISIBILITY);
        sources.setConfigList(tenantId, source.id(), BOARDS, GSON.toJson(boards));
    }
}
