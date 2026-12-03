package in.pawsaathi.pune.repository;

import in.pawsaathi.pune.entity.Refund;
import in.pawsaathi.pune.entity.RefundStatus;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface RefundRepository extends JpaRepository<Refund, Long> {
    boolean existsByPaymentId(long paymentId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Refund r WHERE r.id=:id")
    Optional<Refund> findLockedById(@Param("id") long id);

    @Query("SELECT r FROM Refund r WHERE r.status<>:excluded ORDER BY r.createdAt")
    List<Refund> findUnresolved(@Param("excluded") RefundStatus excluded);
}
