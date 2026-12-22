package com.tools0.source.trello;

import com.tools0.source.trello.TrelloClient.BoardContent;
import com.tools0.source.trello.TrelloClient.BoardList;
import com.tools0.source.trello.TrelloClient.CardInfo;
import com.tools0.source.trello.TrelloClient.CreatedCard;
import com.tools0.source.trello.TrelloClient.Label;
import com.tools0.source.trello.TrelloClient.Member;
import com.tools0.zer0.Zer0Issuer.TrelloCredential;
import java.io.IOException;
import java.util.List;

/**
 * {@link TrelloClient} bound to one credential borrowed from Zer0 ({@link TrelloAccess}). When Trello answers 401
 * the credential is dropped from the cache and {@link TrelloClient.Rejected} is thrown, whose message says to
 * reconnect Trello in Zer0.
 */
public final class TrelloSession {

    private interface Call<T> {
        T run(String key, String token) throws IOException;
    }

    private interface Write {
        void run(String key, String token) throws IOException;
    }

    private final TrelloClient client;
    private final TrelloCredential credential;
    private final Runnable drop;

    TrelloSession(TrelloClient client, TrelloCredential credential, Runnable drop) {
        this.client = client;
        this.credential = credential;
        this.drop = drop;
    }

    /** The Trello username Zer0 is connected as; may be null. */
    public String account() {
        return credential.account();
    }

    public List<TrelloBoard> boards() throws IOException {
        return call(client::boards);
    }

    public BoardContent board(String boardId) throws IOException {
        return call((k, t) -> client.board(k, t, boardId));
    }

    public List<BoardList> lists(String boardId) throws IOException {
        return call((k, t) -> client.lists(k, t, boardId));
    }

    public int countCards(String boardId, int cap) throws IOException {
        return call((k, t) -> client.countCards(k, t, boardId, cap));
    }

    public CreatedCard createCard(String listId, String name, String desc) throws IOException {
        return call((k, t) -> client.createCard(k, t, listId, name, desc));
    }

    public CardInfo card(String cardIdOrShortLink) throws IOException {
        return call((k, t) -> client.card(k, t, cardIdOrShortLink));
    }

    public List<Member> boardMembers(String boardId) throws IOException {
        return call((k, t) -> client.boardMembers(k, t, boardId));
    }

    public List<Member> searchMembers(String query, String boardId) throws IOException {
        return call((k, t) -> client.searchMembers(k, t, query, boardId));
    }

    public List<Label> boardLabels(String boardId) throws IOException {
        return call((k, t) -> client.boardLabels(k, t, boardId));
    }

    public void updateCard(String cardId, String listId, String due) throws IOException {
        write((k, t) -> client.updateCard(k, t, cardId, listId, due));
    }

    public void addMember(String cardId, String memberId) throws IOException {
        write((k, t) -> client.addMember(k, t, cardId, memberId));
    }

    public void addLabel(String cardId, String labelId) throws IOException {
        write((k, t) -> client.addLabel(k, t, cardId, labelId));
    }

    public void comment(String cardId, String text) throws IOException {
        write((k, t) -> client.comment(k, t, cardId, text));
    }

    private void write(Write write) throws IOException {
        call((k, t) -> {
            write.run(k, t);
            return null;
        });
    }

    private <T> T call(Call<T> call) throws IOException {
        try {
            return call.run(credential.key(), credential.token());
        } catch (TrelloClient.Rejected e) {
            drop.run();
            throw e;
        }
    }

    @Override
    public String toString() {
        return "TrelloSession[" + credential + "]";
    }
}
