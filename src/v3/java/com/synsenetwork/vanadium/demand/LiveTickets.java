package com.synsenetwork.vanadium.demand;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;

/** The {@link TicketType#PLAYER_LOADING} tickets of a live level. Minecraft does what follows from them. */
final class LiveTickets implements DemandHost {
    private final PlayerDemandAccess tickets;

    /** Has no timeout and so never changes. All chunks share it. */
    private final Ticket ticket =
            new Ticket(TicketType.PLAYER_LOADING, ChunkLevel.byStatus(FullChunkStatus.ENTITY_TICKING));

    LiveTickets(PlayerDemandAccess tickets) {
        this.tickets = tickets;
    }

    @Override
    public void addTicket(long chunk) {
        this.tickets.vanadium$ticketStorage().addTicket(chunk, this.ticket);
    }

    @Override
    public void removeTicket(long chunk) {
        this.tickets.vanadium$ticketStorage().removeTicket(chunk, this.ticket);
    }

    /** The holder exists since the update that followed the ticket, and has the future for it since then. */
    @Override
    public boolean isLoading(long chunk) {
        ChunkHolder holder = this.tickets.vanadium$chunk(chunk);
        return holder != null && !holder.getEntityTickingChunkFuture().isDone();
    }
}
