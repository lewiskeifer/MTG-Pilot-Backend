package keifer.persistence;

import keifer.persistence.model.CardEntity;
import keifer.service.model.CardCondition;
import org.springframework.data.repository.CrudRepository;

import java.util.List;

public interface CardRepository extends CrudRepository<CardEntity, Long> {

    List<CardEntity> findAll();

    CardEntity findOneById(Long id);

    CardEntity findTopByUrlAndCardConditionAndIsFoilOrderByIdAsc(String url, CardCondition cardCondition, Boolean isFoil);

}
