package work.osmosis.stream.library;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * One video of the library: where its file is, what is known about it, and how far it was watched.
 * There is one owner, so the place a video was left at belongs to the video itself and follows the
 * owner from the phone to the TV.
 */
@Entity
@Table(name = "video")
public class Video {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The file's name inside the videos folder. */
    @Column(nullable = false, unique = true, length = 300)
    private String file;

    @Column(nullable = false, length = 300)
    private String title;

    @Column(nullable = false, columnDefinition = "bigint default 0")
    private long size;

    /** Seconds; unknown until the file has been read (or a player has said). */
    private Double duration;

    private Integer width;

    private Integer height;

    @Column(length = 40)
    private String videoCodec;

    @Column(length = 40)
    private String audioCodec;

    /** The still picture's file inside the posters folder; none until one has been made. */
    @Column(length = 80)
    private String poster;

    /** True once the file has been read for its length and picture, whether or not that worked. */
    @Column(nullable = false, columnDefinition = "boolean default false")
    private boolean probed;

    @Column(nullable = false)
    private Instant addedAt;

    /** Seconds into the video where it was left; 0 when not started or finished. */
    @Column(nullable = false, columnDefinition = "double precision default 0")
    private double position;

    /** When it was last played. */
    private Instant watchedAt;

    /** Watched to the end. */
    @Column(nullable = false, columnDefinition = "boolean default false")
    private boolean finished;

    /** Set when deleted on the page: the file goes a moment later, unless the delete is undone first. */
    private Instant deletedAt;

    protected Video() {
    }

    public Video(String file, String title, long size, Instant addedAt) {
        this.file = file;
        this.title = title;
        this.size = size;
        this.addedAt = addedAt;
    }

    public Long getId() {
        return id;
    }

    public String getFile() {
        return file;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public long getSize() {
        return size;
    }

    public Double getDuration() {
        return duration;
    }

    public void setDuration(Double duration) {
        this.duration = duration;
    }

    public Integer getWidth() {
        return width;
    }

    public void setWidth(Integer width) {
        this.width = width;
    }

    public Integer getHeight() {
        return height;
    }

    public void setHeight(Integer height) {
        this.height = height;
    }

    public String getVideoCodec() {
        return videoCodec;
    }

    public void setVideoCodec(String videoCodec) {
        this.videoCodec = videoCodec;
    }

    public String getAudioCodec() {
        return audioCodec;
    }

    public void setAudioCodec(String audioCodec) {
        this.audioCodec = audioCodec;
    }

    public String getPoster() {
        return poster;
    }

    public void setPoster(String poster) {
        this.poster = poster;
    }

    public boolean isProbed() {
        return probed;
    }

    public void setProbed(boolean probed) {
        this.probed = probed;
    }

    public Instant getAddedAt() {
        return addedAt;
    }

    public double getPosition() {
        return position;
    }

    public void setPosition(double position) {
        this.position = position;
    }

    public Instant getWatchedAt() {
        return watchedAt;
    }

    public void setWatchedAt(Instant watchedAt) {
        this.watchedAt = watchedAt;
    }

    public boolean isFinished() {
        return finished;
    }

    public void setFinished(boolean finished) {
        this.finished = finished;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }
}
