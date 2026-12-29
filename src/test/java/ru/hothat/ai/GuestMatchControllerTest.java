package ru.hothat.ai;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class GuestMatchControllerTest {
    @Test void waitForPairsKeepOddGuestAndDoNotDuplicateTickets() {
        for (int n=4;n<=9;n++) {
            var rooms=mock(PracticeRoomService.class);
            when(rooms.quick(anyList())).thenReturn("table");
            var queue=new GuestMatchController(rooms);
            for(int i=0;i<n;i++) assertThat(queue.enqueue("u"+i,1000).state()).isEqualTo("waiting");
            assertThat(queue.enqueue("u0",8999).remainingMs()).isEqualTo(1);
            assertThat(queue.enqueue("u0",9000).players()).isEqualTo(n/2*2);
            assertThat(queue.enqueue("u1",9001).roomId()).isEqualTo("table");
            verify(rooms,times(1)).quick(anyList());
            if(n%2==1)assertThat(queue.enqueue("u"+(n-1),9002).players()).isEqualTo(1);
            assertThat(queue.enqueue("late",30000).players()).isEqualTo(1);
        }
    }
}
