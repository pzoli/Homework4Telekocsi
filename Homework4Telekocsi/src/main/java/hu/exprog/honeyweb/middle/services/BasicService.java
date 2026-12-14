package hu.exprog.honeyweb.middle.services;

import java.lang.reflect.InvocationTargetException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;

import javax.persistence.EntityManager;
import javax.persistence.Query;
import javax.persistence.TypedQuery;
import javax.persistence.criteria.CriteriaBuilder;
import javax.persistence.criteria.CriteriaQuery;
import javax.persistence.criteria.Expression;
import javax.persistence.criteria.From;
import javax.persistence.criteria.Join;
import javax.persistence.criteria.JoinType;
import javax.persistence.criteria.Path;
import javax.persistence.criteria.Predicate;
import javax.persistence.criteria.Root;

import org.apache.commons.beanutils.BeanUtils;
import org.primefaces.model.SortOrder;

public abstract class BasicService<T> {

	public void persist(T item) {
		getEm().persist(item);
	}

	public T merge(T item) {
		return getEm().merge(item);
	}

	public void remove(T item) throws IllegalAccessException, InvocationTargetException, NoSuchMethodException {
		Long id = Long.valueOf(BeanUtils.getProperty(item, "id"));
		item = getEm().find(getDomainClass(), id);
		getEm().remove(item);
	}

	public T find(Class<T> type, Long primaryKey) {
		T result = (T) getEm().find(type, primaryKey);
		if (result != null) {
			getLogger().info("Find by Id [" + primaryKey + "]" + result);
		} else {
			getLogger().severe("Object not found with [id:" + primaryKey + "]");
		}
		return result;
	}

	protected abstract String buildQueryString(Map<String, Object> filters);

	protected abstract Query buildCountQuery(Map<String, Object> filters);

	protected abstract Query buildQuery(String sortField, SortOrder sortOrder, Map<String, Object> filters);

	protected abstract void setQueryParams(Query q, Map<String, Object> filters);

	@SuppressWarnings("unchecked")
	public List<T> findRangeByQString(int first, int pageSize, String sortField, SortOrder sortOrder, Map<String, Object> filters) {
		List<T> result = null;
		Query q = buildQuery(sortField, sortOrder, filters);
		setQueryParams(q, filters);
		q.setFirstResult(first);
		q.setMaxResults(pageSize);
		result = q.getResultList();
		return result;
	}

	public List<T> findAll() {
		List<T> result = null;
		Query q = getEm().createQuery("from " + getDomainClass().getName());
		result = q.getResultList();
		return result;
	}

	@SuppressWarnings("unchecked")
	public List<T> findRange(int first, int pageSize, String sortField,
	        hu.exprog.honeyweb.middle.services.SortOrder sortOrder, Map<String, Object> filters) {
	    CriteriaBuilder builder = getEm().getCriteriaBuilder();
	    CriteriaQuery<T> cq = builder.createQuery(getDomainClass());
	    Root<T> from = cq.from(getDomainClass());
	    cq.select(from);

	    // Joinok gyorsítótárazása a teljes lekérdezésen belül (filter + sort közös használata)
	    Map<String, Join<?, ?>> joinCache = new HashMap<>();

	    if (filters != null && !filters.isEmpty()) {
	        List<Predicate> predicateList = preparePredicates(filters, from, builder, joinCache);
	        if (!predicateList.isEmpty()) {
	            cq.where(builder.and(predicateList.toArray(new Predicate[0])));
	        }
	    }

	    if (sortField != null && !sortField.isEmpty()) {
	        Path<?> sortPath = resolvePath(from, sortField, joinCache, JoinType.LEFT);
	        if (sortPath != null) {
	            if (sortOrder == hu.exprog.honeyweb.middle.services.SortOrder.ASCENDING) {
	                cq.orderBy(builder.asc(sortPath));
	            } else if (sortOrder == hu.exprog.honeyweb.middle.services.SortOrder.DESCENDING) {
	                cq.orderBy(builder.desc(sortPath));
	            }
	        }
	    }

	    TypedQuery<T> q = getEm().createQuery(cq);
	    q.setMaxResults(pageSize);
	    q.setFirstResult(first);
	    return q.getResultList();
	}

	private List<Predicate> preparePredicates(Map<String, Object> filters, Root<T> from,
	        CriteriaBuilder builder, Map<String, Join<?, ?>> joinCache) {
	    List<Predicate> predicateList = new ArrayList<>();
	    SimpleDateFormat dateParser = new SimpleDateFormat("yyyy-MM-dd");

	    for (Entry<String, Object> filter : filters.entrySet()) {
	        if (filter.getValue() == null) {
	            continue;
	        }
	        String field = filter.getKey();
	        Path<?> path = resolvePath(from, field, joinCache, JoinType.INNER);

	        if (path != null) {
	            Predicate predicate = null;
	            Class<?> javaType = path.getJavaType();

	            if (javaType.equals(String.class)) {
	                Expression<String> lowerExpr = builder.lower(path.as(String.class));
	                String pattern = (filter.getValue().toString() + "%").toLowerCase();
	                predicate = builder.like(lowerExpr, pattern);
	            } else if (javaType.equals(Boolean.class) || javaType.equals(boolean.class)) {
	                boolean boolVal = filter.getValue().toString().toLowerCase().startsWith("t");
	                predicate = boolVal ? builder.isTrue(path.as(Boolean.class)) : builder.isFalse(path.as(Boolean.class));
	            } else if (javaType.equals(Integer.class) || javaType.equals(int.class)) {
	                predicate = builder.ge(path.as(Integer.class), Integer.valueOf(filter.getValue().toString()));
	            } else if (javaType.equals(Date.class)) {
	                try {
	                    Date parsedDate = dateParser.parse(filter.getValue().toString());
	                    predicate = builder.equal(path.as(Date.class), parsedDate);
	                } catch (Exception e) {
	                    // Érvénytelen dátum formátum kezelése / naplózása
	                }
	            } else {
	                predicate = builder.equal(path, filter.getValue());
	            }

	            if (predicate != null) {
	                predicateList.add(predicate);
	            }
	        }
	    }
	    return predicateList;
	}

	/**
	 * Felold egy tetszőleges mélységű pontozott útvonalat (pl. "almak.erett.szin"),
	 * és újrahasznosítja a már létrehozott joinokat.
	 */
	private Path<?> resolvePath(Root<T> root, String fieldPath, Map<String, Join<?, ?>> joinCache, JoinType joinType) {
	    String[] parts = fieldPath.split("\\.");
	    From<?, ?> currentFrom = root;
	    StringBuilder pathBuilder = new StringBuilder();

	    // Az utolsó elem előtti összes szegmensen végigjoinolunk
	    for (int i = 0; i < parts.length - 1; i++) {
	        String segment = parts[i];
	        if (i > 0) {
	            pathBuilder.append(".");
	        }
	        pathBuilder.append(segment);
	        String currentKey = pathBuilder.toString();

	        Join<?, ?> join = joinCache.get(currentKey);
	        if (join == null) {
	            join = currentFrom.join(segment, joinType);
	            joinCache.put(currentKey, join);
	        }
	        currentFrom = join;
	    }

	    // Az utolsó elem maga a tulajdonság (Path)
	    return currentFrom.get(parts[parts.length - 1]);
	}
	
	public int count(Map<String, Object> actualFilters) {
	    CriteriaBuilder builder = getEm().getCriteriaBuilder();
	    CriteriaQuery<Long> cq = builder.createQuery(Long.class);
	    Root<T> from = cq.from(getDomainClass());

	    // countDistinct biztosítja, hogy a OneToMany joinok ne sokszorozzák meg a darabszámot
	    cq.select(builder.countDistinct(from));

	    Map<String, Join<?, ?>> joinCache = new HashMap<>();

	    if (actualFilters != null && !actualFilters.isEmpty()) {
	        List<Predicate> predicateList = preparePredicates(actualFilters, from, builder, joinCache);
	        if (!predicateList.isEmpty()) {
	            cq.where(builder.and(predicateList.toArray(new Predicate[0])));
	        }
	    }

	    TypedQuery<Long> q = getEm().createQuery(cq);
	    Long result = q.getSingleResult();
	    return result != null ? result.intValue() : 0;
	}
	
	public int countByQString(Map<String, Object> actualFilters) {
		int result = 0;
		Query q = buildCountQuery(actualFilters);
		result = ((Long) q.getSingleResult()).intValue();
		return result;
	}

	public abstract EntityManager getEm();

	public abstract Logger getLogger();

	public abstract T find(T item);

	public abstract Class<T> getDomainClass();
}
