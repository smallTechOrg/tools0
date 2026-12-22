package com.tools0.source.trello;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** An in-memory Trello. Records every call that writes. */
public class FakeTrelloClient implements TrelloClient {

    public record CreateCall(String key, String token, String listId, String name, String desc) {}

    /** What Zer0 lends (the fake Zer0 and {@link TrelloAccessTest} lend the same). */
    public static final String GOOD_KEY = "trello-key-abc";
    public static final String GOOD_TOKEN = "trello-token-xyz";

    public volatile Account account = new Account("Asha Rao", "asharao");
    public final List<TrelloBoard> boards = new CopyOnWriteArrayList<>(List.of(
            new TrelloBoard("b1", "Roadmap"), new TrelloBoard("b2", "Hiring")));
    public final Map<String, BoardContent> content = new LinkedHashMap<>();
    public final List<CreateCall> creates = new CopyOnWriteArrayList<>();
    public final List<String> boardsRead = new CopyOnWriteArrayList<>();
    public volatile IOException readFailure;
    public volatile IOException createFailure;
    public volatile CreatedCard createResult = new CreatedCard("c-new", "https://trello.com/c/NewCard");
    /** Boards whose content cannot be read. */
    public final List<String> brokenBoards = new CopyOnWriteArrayList<>();
    /** Boards whose read fails with a non-404 error (Trello trouble), not "not found". */
    public final List<String> failingBoards = new CopyOnWriteArrayList<>();
    /** When not null, any other key and token is rejected. */
    public volatile String acceptedKey;
    public volatile String acceptedToken;

    /** Back to the state of a new fake. */
    public void reset() {
        account = new Account("Asha Rao", "asharao");
        boards.clear();
        boards.addAll(List.of(new TrelloBoard("b1", "Roadmap"), new TrelloBoard("b2", "Hiring")));
        content.clear();
        creates.clear();
        boardsRead.clear();
        readFailure = null;
        createFailure = null;
        createResult = new CreatedCard("c-new", "https://trello.com/c/NewCard");
        brokenBoards.clear();
        failingBoards.clear();
        acceptedKey = null;
        acceptedToken = null;
        cardInfos.clear();
        membersByBoard.clear();
        labelsByBoard.clear();
        searchResults.clear();
        writes.clear();
    }

    private void check(String key, String token) throws IOException {
        if (acceptedKey != null && (!acceptedKey.equals(key) || !acceptedToken.equals(token))) {
            throw new Rejected();
        }
        if (readFailure != null) {
            throw readFailure;
        }
    }

    @Override
    public Account me(String key, String token) throws IOException {
        check(key, token);
        return account;
    }

    @Override
    public List<TrelloBoard> boards(String key, String token) throws IOException {
        check(key, token);
        return List.copyOf(boards);
    }

    @Override
    public BoardContent board(String key, String token, String boardId) throws IOException {
        check(key, token);
        boardsRead.add(boardId);
        if (failingBoards.contains(boardId)) {
            throw new IOException("Trello answered HTTP 500");
        }
        if (brokenBoards.contains(boardId)) {
            throw new IOException("Trello could not find that board or card (HTTP 404)");
        }
        BoardContent board = content.get(boardId);
        if (board == null) {
            throw new IOException("Trello could not find that board or card (HTTP 404)");
        }
        return board;
    }

    @Override
    public List<BoardList> lists(String key, String token, String boardId) throws IOException {
        check(key, token);
        BoardContent board = content.get(boardId);
        return board == null ? List.of() : board.lists();
    }

    @Override
    public int countCards(String key, String token, String boardId, int cap) throws IOException {
        check(key, token);
        BoardContent board = content.get(boardId);
        return board == null ? 0 : Math.min(cap, board.cards().size());
    }

    @Override
    public CreatedCard createCard(String key, String token, String listId, String name, String desc)
            throws IOException {
        creates.add(new CreateCall(key, token, listId, name, desc));
        if (createFailure != null) {
            throw createFailure;
        }
        return createResult;
    }

    /** Cards {@link #card(String, String, String)} finds, by id and by short link. */
    public final Map<String, CardInfo> cardInfos = new LinkedHashMap<>();
    public final Map<String, List<Member>> membersByBoard = new LinkedHashMap<>();
    public final Map<String, List<Label>> labelsByBoard = new LinkedHashMap<>();
    /** What /search/members returns, by query. */
    public final Map<String, List<Member>> searchResults = new LinkedHashMap<>();
    /** Every write: {@code update:<card>:<list>:<due>}, {@code member:<card>:<id>}, {@code label:<card>:<id>}, {@code comment:<card>:<text>}. */
    public final List<String> writes = new CopyOnWriteArrayList<>();

    @Override
    public CardInfo card(String key, String token, String cardIdOrShortLink) throws IOException {
        check(key, token);
        CardInfo card = cardInfos.get(cardIdOrShortLink);
        if (card == null) {
            throw new IOException(HttpTrelloClient.NOT_FOUND);
        }
        return card;
    }

    @Override
    public List<Member> boardMembers(String key, String token, String boardId) throws IOException {
        check(key, token);
        return List.copyOf(membersByBoard.getOrDefault(boardId, List.of()));
    }

    @Override
    public List<Member> searchMembers(String key, String token, String query, String boardId) throws IOException {
        check(key, token);
        return List.copyOf(searchResults.getOrDefault(query, List.of()));
    }

    @Override
    public List<Label> boardLabels(String key, String token, String boardId) throws IOException {
        check(key, token);
        return List.copyOf(labelsByBoard.getOrDefault(boardId, List.of()));
    }

    @Override
    public void updateCard(String key, String token, String cardId, String listId, String due) throws IOException {
        check(key, token);
        if (listId != null || due != null) {
            writes.add("update:" + cardId + ":" + listId + ":" + due);
        }
    }

    @Override
    public void addMember(String key, String token, String cardId, String memberId) throws IOException {
        check(key, token);
        writes.add("member:" + cardId + ":" + memberId);
    }

    @Override
    public void addLabel(String key, String token, String cardId, String labelId) throws IOException {
        check(key, token);
        writes.add("label:" + cardId + ":" + labelId);
    }

    @Override
    public void comment(String key, String token, String cardId, String text) throws IOException {
        check(key, token);
        writes.add("comment:" + cardId + ":" + text);
    }

    public static Card card(String id, String name, String listId, Instant lastActivity) {
        return new Card(id, name, "Description of " + name, listId, Instant.parse("2026-04-10T12:00:00Z"), false,
                lastActivity, "https://trello.com/c/" + id, List.of("urgent"), List.of("Priya Nair"),
                List.of(new Checklist("Launch steps", List.of(new ChecklistItem("Write copy", true),
                        new ChecklistItem("Ship it", false)))),
                new ArrayList<>(List.of(new Comment("Marco Diaz", "Waiting on legal", Instant.parse("2026-03-02T10:00:00Z")))));
    }

    public static BoardContent board(String id, String name, Instant lastActivity, List<Card> cards) {
        return new BoardContent(id, name, "Plans for " + name, "https://trello.com/b/" + id, lastActivity,
                List.of(new BoardList("l-todo", "To do"), new BoardList("l-doing", "Doing")), cards);
    }
}
