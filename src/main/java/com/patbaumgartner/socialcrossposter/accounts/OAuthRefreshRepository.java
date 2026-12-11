package com.patbaumgartner.socialcrossposter.accounts;

import java.util.Optional;

import org.springframework.data.repository.CrudRepository;

public interface OAuthRefreshRepository extends CrudRepository<OAuthRefresh, Long> {

	Optional<OAuthRefresh> findByConnectionId(Long connectionId);

	void deleteByConnectionId(Long connectionId);

}
