package com.tools0.source.trello;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * The network edge to Trello. Every call takes the key and token explicitly: they are borrowed from Zer0 per
 * call (SMA-219, see {@link TrelloAccess}), never stored by tools0. Throws {@link Rejected} when Trello rejects
 * them (HTTP 401). Its writes are {@link #createCard}, {@link #updateCard}, {@link #addMember},
 * {@link #addLabel} and {@link #comment}; everything else reads.
 */
public interface TrelloClient {

    /** Trello answered 401 to the key and token: Zer0's Trello connection needs reconnecting. */
    final class Rejected extends com.tools0.source.SourceAccessException {
        public static final String MESSAGE =
                "Trello refused Zer0's connection. Ask a Zer0 admin to reconnect Trello in Zer0.";

        public Rejected() {
            super(MESSAGE);
        }
    }

    /** The member the token belongs to. */
    record Account(String fullName, String username) {}

    record BoardList(String id, String name) {}

    record Comment(String authorName, String text, Instant date) {}

    record ChecklistItem(String name, boolean complete) {}

    record Checklist(String name, List<ChecklistItem> items) {}

    record Card(
            String id,
            String name,
            String desc,
            String listId,
            Instant due,
            boolean dueComplete,
            Instant lastActivity,
            String shortUrl,
            List<String> labels,
            List<String> members,
            List<Checklist> checklists,
            List<Comment> comments) {}

    /** A board with its open lists and open cards (comments, checklists, labels and members included). */
    record BoardContent(
            String id, String name, String desc, String shortUrl, Instant lastActivity, List<BoardList> lists,
            List<Card> cards) {}

    record CreatedCard(String id, String url) {}

    /** A member; {@code email} is null unless Trello shows it to the connected account. */
    record Member(String id, String fullName, String username, String email) {}

    record Label(String id, String name, String color) {}

    /** One card as the MCP tools show it. {@code url} is the short link. */
    record CardInfo(
            String id,
            String name,
            String url,
            String boardId,
            String listId,
            String listName,
            boolean closed,
            Instant due,
            boolean dueComplete,
            Instant lastActivity,
            List<Member> members,
            List<String> labelIds) {}

    Account me(String key, String token) throws IOException;

    /** The member's open boards. */
    List<TrelloBoard> boards(String key, String token) throws IOException;

    BoardContent board(String key, String token, String boardId) throws IOException;

    /** The open lists of a board, in board order. */
    List<BoardList> lists(String key, String token, String boardId) throws IOException;

    /** How many open cards the board has; stops counting at {@code cap} and returns {@code cap}. */
    int countCards(String key, String token, String boardId, int cap) throws IOException;

    /** Creates a card at the top of a list. */
    CreatedCard createCard(String key, String token, String listId, String name, String desc) throws IOException;

    /** A card by its id or short link (the part after /c/ in its URL). */
    CardInfo card(String key, String token, String cardIdOrShortLink) throws IOException;

    /** The members of a board, with their email where Trello shows it. */
    List<Member> boardMembers(String key, String token, String boardId) throws IOException;

    /** Trello's member search ({@code /search/members}) limited to one board; matches names, usernames and emails. */
    List<Member> searchMembers(String key, String token, String query, String boardId) throws IOException;

    /** The labels defined on a board. */
    List<Label> boardLabels(String key, String token, String boardId) throws IOException;

    /** Moves a card to a list and/or sets its due date (ISO 8601); a null argument is left as it is. */
    void updateCard(String key, String token, String cardId, String listId, String due) throws IOException;

    void addMember(String key, String token, String cardId, String memberId) throws IOException;

    void addLabel(String key, String token, String cardId, String labelId) throws IOException;

    /** Adds a comment to a card. */
    void comment(String key, String token, String cardId, String text) throws IOException;
}
