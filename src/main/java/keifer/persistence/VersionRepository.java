package keifer.persistence;

import keifer.persistence.model.VersionEntity;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.repository.CrudRepository;

import java.util.List;

public interface VersionRepository extends CrudRepository<VersionEntity, Long> {

    @Cacheable("versionsByGroupId")
    VersionEntity findTopByGroupId(Integer groupId);

    VersionEntity findTopByName(String name);

    List<VersionEntity> findAllByGroupId(Integer groupId);

}
