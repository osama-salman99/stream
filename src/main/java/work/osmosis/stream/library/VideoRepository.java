package work.osmosis.stream.library;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface VideoRepository extends JpaRepository<Video, Long> {

    /** The library as the page shows it: newest first, without what was just deleted. */
    List<Video> findByDeletedAtIsNullOrderByAddedAtDescIdDesc();

    Optional<Video> findByIdAndDeletedAtIsNull(Long id);

    List<Video> findByDeletedAtBefore(Instant cutoff);

    List<Video> findByProbedFalseAndDeletedAtIsNull();

    // Each change below writes only its own columns. A film is being read in the background (and a second
    // copy of the app runs during a release) while someone watches or renames it; saving a whole row from
    // an older read would undo what the other just wrote.

    /** What was read from the file. */
    @Transactional
    @Modifying
    @Query("update Video v set v.duration = coalesce(:duration, v.duration), v.width = :width, v.height = :height, "
            + "v.videoCodec = :video, v.audioCodec = :audio, v.poster = :poster, v.probed = true where v.id = :id")
    int read(Long id, Double duration, Integer width, Integer height, String video, String audio, String poster);

    /** The length the player reports, for a file whose length could not be read. */
    @Transactional
    @Modifying
    @Query("update Video v set v.duration = :duration where v.id = :id and v.duration is null")
    int lengthFromPlayer(Long id, double duration);

    @Transactional
    @Modifying
    @Query("update Video v set v.position = :position, v.finished = :finished, v.watchedAt = :at where v.id = :id")
    int left(Long id, double position, boolean finished, Instant at);

    @Transactional
    @Modifying
    @Query("update Video v set v.title = :title where v.id = :id")
    int rename(Long id, String title);

    @Transactional
    @Modifying
    @Query("update Video v set v.deletedAt = :at where v.id = :id")
    int deletedAt(Long id, Instant at);
}
